using System;
using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Reflection;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Windows.ApplicationModel;

namespace BTController.App.Services;

public sealed record UpdateCheckResult(
    bool IsSuccess,
    bool IsUpdateAvailable,
    string CurrentVersion,
    string? LatestVersion = null,
    string? ReleaseNotes = null,
    string? DownloadUrl = null,
    string? AssetFileName = null,
    long AssetSize = 0,
    string? HtmlUrl = null,
    string? ErrorMessage = null,
    string? Sha256Digest = null);

public sealed class UpdateService
{
    private const string RepoOwner = "pastur253";
    private const string RepoName = "BTController";
    private const string LatestReleaseApiUrl = $"https://api.github.com/repos/{RepoOwner}/{RepoName}/releases/latest";

    private const int MaxRedirects = 10;
    private static readonly string UpdatesRootDir = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "BTController",
        "Updates");

    private static readonly HttpClient Http = CreateHttpClient(allowAutoRedirect: true);
    private static readonly HttpClient DownloadHttp = CreateHttpClient(allowAutoRedirect: false);

    public UpdateCheckResult? LastResult { get; private set; }

    private static HttpClient CreateHttpClient(bool allowAutoRedirect)
    {
        var handler = new HttpClientHandler
        {
            AllowAutoRedirect = allowAutoRedirect
        };
        var client = new HttpClient(handler)
        {
            Timeout = TimeSpan.FromSeconds(30)
        };
        client.DefaultRequestHeaders.UserAgent.ParseAdd($"BTController-Windows/{GetCurrentVersionStatic()}");
        client.DefaultRequestHeaders.Accept.ParseAdd("application/vnd.github.v3+json");
        return client;
    }

    private static bool IsTrustedGitHubReleaseUrl(string? url)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri)) return false;
        if (!string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase)) return false;
        string host = uri.Host;
        return string.Equals(host, "github.com", StringComparison.OrdinalIgnoreCase) ||
               host.EndsWith(".githubusercontent.com", StringComparison.OrdinalIgnoreCase);
    }

    private static bool IsTrustedGitHubPageUrl(string? url)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri)) return false;
        if (!string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase)) return false;
        return string.Equals(uri.Host, "github.com", StringComparison.OrdinalIgnoreCase);
    }

    private static string? ExtractSha256Digest(JsonElement asset)
    {
        if (!asset.TryGetProperty("digest", out var digestProp) || digestProp.ValueKind != JsonValueKind.String)
        {
            return null;
        }

        string? raw = digestProp.GetString();
        if (string.IsNullOrWhiteSpace(raw) || !raw.StartsWith("sha256:", StringComparison.OrdinalIgnoreCase))
        {
            return null;
        }

        string hex = raw["sha256:".Length..].Trim().ToLowerInvariant();
        if (hex.Length != 64) return null;

        foreach (char c in hex)
        {
            if (!Uri.IsHexDigit(c)) return null;
        }

        return hex;
    }

    public string GetCurrentVersion() => GetCurrentVersionStatic();

    private static string GetCurrentVersionStatic()
    {
        try
        {
            var pkgVersion = Package.Current.Id.Version;
            return $"{pkgVersion.Major}.{pkgVersion.Minor}.{pkgVersion.Build}";
        }
        catch
        {
            var asmVersion = Assembly.GetExecutingAssembly().GetName().Version;
            if (asmVersion != null)
            {
                return $"{asmVersion.Major}.{asmVersion.Minor}.{Math.Max(0, asmVersion.Build)}";
            }
            return "1.0.0";
        }
    }

    public async Task<UpdateCheckResult> CheckForUpdateAsync(CancellationToken cancellationToken = default)
    {
        string currentVersion = GetCurrentVersion();

        try
        {
            using var response = await Http.GetAsync(LatestReleaseApiUrl, cancellationToken);
            if (!response.IsSuccessStatusCode)
            {
                return new UpdateCheckResult(
                    IsSuccess: false,
                    IsUpdateAvailable: false,
                    CurrentVersion: currentVersion,
                    ErrorMessage: $"Ошибка GitHub API: HTTP {(int)response.StatusCode}");
            }

            string jsonText = await response.Content.ReadAsStringAsync(cancellationToken);
            using var doc = JsonDocument.Parse(jsonText);
            var root = doc.RootElement;

            string tagName = root.TryGetProperty("tag_name", out var tagProp)
                ? tagProp.GetString()?.Trim() ?? ""
                : "";
            string defaultReleasesUrl = $"https://github.com/{RepoOwner}/{RepoName}/releases";
            string rawHtmlUrl = root.TryGetProperty("html_url", out var htmlProp)
                ? htmlProp.GetString() ?? defaultReleasesUrl
                : defaultReleasesUrl;
            string htmlUrl = IsTrustedGitHubPageUrl(rawHtmlUrl) ? rawHtmlUrl : defaultReleasesUrl;
            string releaseNotes = root.TryGetProperty("body", out var bodyProp)
                ? bodyProp.GetString()?.Trim() ?? ""
                : "";

            string? downloadUrl = null;
            string? assetFileName = null;
            long assetSize = 0;
            string? sha256Digest = null;

            if (root.TryGetProperty("assets", out var assetsProp) && assetsProp.ValueKind == JsonValueKind.Array)
            {
                int bestScore = -1;
                foreach (var asset in assetsProp.EnumerateArray())
                {
                    string name = asset.TryGetProperty("name", out var nameProp) ? nameProp.GetString() ?? "" : "";
                    string lower = name.ToLowerInvariant();
                    string url = asset.TryGetProperty("browser_download_url", out var urlProp) ? urlProp.GetString() ?? "" : "";
                    long size = asset.TryGetProperty("size", out var sizeProp) && sizeProp.TryGetInt64(out var s) ? s : 0;

                    if (string.IsNullOrWhiteSpace(url) || !IsTrustedGitHubReleaseUrl(url)) continue;

                    int score = -1;
                    if (lower == "btcontroller-setup.exe") score = 100;
                    else if (lower.EndsWith(".exe")) score = 50;
                    else if (lower.EndsWith(".msix")) score = 10;

                    if (score > bestScore)
                    {
                        bestScore = score;
                        downloadUrl = url;
                        assetFileName = name;
                        assetSize = size;
                        sha256Digest = ExtractSha256Digest(asset);
                    }
                }
            }

            string cleanRemote = CleanVersion(tagName);
            string cleanCurrent = CleanVersion(currentVersion);

            if (string.IsNullOrWhiteSpace(cleanRemote))
            {
                return new UpdateCheckResult(
                    IsSuccess: false,
                    IsUpdateAvailable: false,
                    CurrentVersion: currentVersion,
                    ErrorMessage: "Не удалось определить версию последнего релиза");
            }

            bool isNewer = CompareVersions(cleanRemote, cleanCurrent) > 0;

            var result = new UpdateCheckResult(
                IsSuccess: true,
                IsUpdateAvailable: isNewer,
                CurrentVersion: currentVersion,
                LatestVersion: cleanRemote,
                ReleaseNotes: releaseNotes,
                DownloadUrl: downloadUrl,
                AssetFileName: assetFileName,
                AssetSize: assetSize,
                HtmlUrl: htmlUrl,
                Sha256Digest: sha256Digest);
            LastResult = result;
            return result;
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            return new UpdateCheckResult(
                IsSuccess: false,
                IsUpdateAvailable: false,
                CurrentVersion: currentVersion,
                ErrorMessage: $"Не удалось проверить обновления: {ex.Message}");
        }
    }

    public async Task<string> DownloadInstallerAsync(
        string downloadUrl,
        string fileName,
        IProgress<double>? progress = null,
        CancellationToken cancellationToken = default,
        string? expectedSha256 = null,
        long expectedSize = 0)
    {
        if (!IsTrustedGitHubReleaseUrl(downloadUrl))
        {
            throw new InvalidOperationException("Разрешена загрузка обновлений только с доверенного HTTPS-адреса GitHub.");
        }

        // Best-effort cleanup of older update directories
        try
        {
            if (Directory.Exists(UpdatesRootDir))
            {
                foreach (var oldDir in Directory.GetDirectories(UpdatesRootDir))
                {
                    try { Directory.Delete(oldDir, recursive: true); } catch { }
                }
            }
        }
        catch { }

        string updateDir = Path.Combine(UpdatesRootDir, Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(updateDir);

        string candidateName = Path.GetFileName(string.IsNullOrWhiteSpace(fileName) ? "BTController-Setup.exe" : fileName);
        string ext = Path.GetExtension(candidateName);
        string safeFileName = (string.Equals(ext, ".exe", StringComparison.OrdinalIgnoreCase) ||
                               string.Equals(ext, ".msix", StringComparison.OrdinalIgnoreCase))
            ? candidateName
            : "BTController-Setup.exe";
        string destinationPath = Path.Combine(updateDir, safeFileName);
        string tempPath = destinationPath + ".download";

        HttpResponseMessage? finalResponse = null;
        try
        {
            Uri currentUri = new(downloadUrl);
            for (int redirectCount = 0; redirectCount < MaxRedirects; redirectCount++)
            {
                if (!string.Equals(currentUri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase))
                {
                    throw new InvalidOperationException("Загрузка обновления прервана: запрещено перенаправление на небезопасный протокол.");
                }

                var response = await DownloadHttp.GetAsync(currentUri, HttpCompletionOption.ResponseHeadersRead, cancellationToken);
                int statusCode = (int)response.StatusCode;

                if (statusCode is 301 or 302 or 303 or 307 or 308)
                {
                    Uri? location = response.Headers.Location;
                    response.Dispose();
                    if (location == null)
                    {
                        throw new InvalidOperationException("Сервер вернул перенаправление без заголовка Location.");
                    }

                    Uri nextUri = location.IsAbsoluteUri ? location : new Uri(currentUri, location);
                    if (!string.Equals(nextUri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase))
                    {
                        throw new InvalidOperationException("Загрузка обновления прервана: запрещено перенаправление на HTTP.");
                    }

                    currentUri = nextUri;
                    continue;
                }

                response.EnsureSuccessStatusCode();
                finalResponse = response;
                break;
            }

            if (finalResponse == null)
            {
                throw new InvalidOperationException("Слишком много перенаправлений при загрузке обновления.");
            }

            long? totalBytes = expectedSize > 0 ? expectedSize : finalResponse.Content.Headers.ContentLength;
            long totalRead = 0;
            byte[] computedHash;

            using (var hasher = IncrementalHash.CreateHash(HashAlgorithmName.SHA256))
            {
                await using (var contentStream = await finalResponse.Content.ReadAsStreamAsync(cancellationToken))
                await using (var fileStream = new FileStream(tempPath, FileMode.Create, FileAccess.Write, FileShare.None, 81920, useAsync: true))
                {
                    var buffer = new byte[81920];
                    int bytesRead;

                    while ((bytesRead = await contentStream.ReadAsync(buffer.AsMemory(0, buffer.Length), cancellationToken)) > 0)
                    {
                        await fileStream.WriteAsync(buffer.AsMemory(0, bytesRead), cancellationToken);
                        hasher.AppendData(buffer, 0, bytesRead);
                        totalRead += bytesRead;

                        if (totalBytes.HasValue && totalBytes.Value > 0)
                        {
                            progress?.Report(Math.Clamp((double)totalRead / totalBytes.Value * 100.0, 0.0, 100.0));
                        }
                    }
                }

                computedHash = hasher.GetHashAndReset();
            }

            if (expectedSize > 0 && totalRead != expectedSize)
            {
                throw new InvalidOperationException("Размер загруженного файла обновления не совпадает с ожидаемым.");
            }

            if (!string.IsNullOrWhiteSpace(expectedSha256))
            {
                string actualHex = Convert.ToHexString(computedHash).ToLowerInvariant();
                string normalizedExpected = expectedSha256.Trim().ToLowerInvariant();
                byte[] actualBytes = Encoding.ASCII.GetBytes(actualHex);
                byte[] expectedBytes = Encoding.ASCII.GetBytes(normalizedExpected);
                if (actualBytes.Length != expectedBytes.Length ||
                    !CryptographicOperations.FixedTimeEquals(actualBytes, expectedBytes))
                {
                    throw new InvalidOperationException("Проверка целостности (SHA-256) файла обновления не пройдена.");
                }
            }

            if (File.Exists(destinationPath))
            {
                File.Delete(destinationPath);
            }
            File.Move(tempPath, destinationPath);
            progress?.Report(100.0);

            return destinationPath;
        }
        catch
        {
            try
            {
                if (File.Exists(tempPath)) File.Delete(tempPath);
            }
            catch { }
            throw;
        }
        finally
        {
            finalResponse?.Dispose();
        }
    }

    public void LaunchInstaller(string installerPath)
    {
        if (string.IsNullOrWhiteSpace(installerPath) || !File.Exists(installerPath))
        {
            throw new InvalidOperationException("Файл установщика не найден.");
        }

        string fullPath = Path.GetFullPath(installerPath);
        string allowedRoot = Path.GetFullPath(UpdatesRootDir).TrimEnd(Path.DirectorySeparatorChar) + Path.DirectorySeparatorChar;
        if (!fullPath.StartsWith(allowedRoot, StringComparison.OrdinalIgnoreCase))
        {
            throw new InvalidOperationException("Недопустимый путь к файлу установщика.");
        }

        string ext = Path.GetExtension(fullPath);
        if (!string.Equals(ext, ".exe", StringComparison.OrdinalIgnoreCase) &&
            !string.Equals(ext, ".msix", StringComparison.OrdinalIgnoreCase))
        {
            throw new InvalidOperationException("Неподдерживаемый формат файла установщика.");
        }

        Process.Start(new ProcessStartInfo
        {
            FileName = fullPath,
            UseShellExecute = true
        });
    }

    private static string CleanVersion(string version)
    {
        if (string.IsNullOrWhiteSpace(version)) return string.Empty;
        string trimmed = version.Trim();
        if (trimmed.StartsWith('v') || trimmed.StartsWith('V'))
        {
            trimmed = trimmed[1..];
        }
        int dashIdx = trimmed.IndexOf('-');
        if (dashIdx >= 0)
        {
            trimmed = trimmed[..dashIdx];
        }
        return trimmed.Trim();
    }

    private static int CompareVersions(string left, string right)
    {
        var leftParts = left.Split('.', StringSplitOptions.RemoveEmptyEntries);
        var rightParts = right.Split('.', StringSplitOptions.RemoveEmptyEntries);
        int maxLen = Math.Max(leftParts.Length, rightParts.Length);

        for (int i = 0; i < maxLen; i++)
        {
            int l = i < leftParts.Length && int.TryParse(leftParts[i], out var lv) ? lv : 0;
            int r = i < rightParts.Length && int.TryParse(rightParts[i], out var rv) ? rv : 0;
            if (l != r) return l.CompareTo(r);
        }

        return 0;
    }
}
