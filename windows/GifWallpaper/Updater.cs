using System.Diagnostics;
using System.Net.Http;
using System.Reflection;
using System.Text.Json;

namespace GifWallpaper;

/// <summary>
/// Updates from the GitHub "latest" release. CI publishes version.json with its build number; a
/// newer build is downloaded into %LOCALAPPDATA%\GifWallpaper\app and started. The new copy tells
/// this one to quit (the existing hand-over) and points "Start with Windows" at itself.
/// </summary>
internal static class Updater
{
    private const string Base = "https://github.com/wyze1/the_coing/releases/download/latest/";
    private static readonly HttpClient Http = CreateClient();

    private static HttpClient CreateClient()
    {
        var c = new HttpClient { Timeout = TimeSpan.FromMinutes(5) };
        c.DefaultRequestHeaders.UserAgent.ParseAdd("GifWallpaper-Updater");
        return c;
    }

    /// <summary>This copy's build number (CI run number; 0 for a local build).</summary>
    public static int CurrentBuild =>
        Math.Max(0, Assembly.GetExecutingAssembly().GetName().Version?.Build ?? 0);

    public static string AppFolder => Path.Combine(Settings.Folder, "app");

    /// <summary>The newest published build number, or null if it can't be read.</summary>
    public static async Task<int?> LatestBuildAsync()
    {
        try
        {
            string json = await Http.GetStringAsync(Base + "version.json");
            using var doc = JsonDocument.Parse(json);
            return doc.RootElement.GetProperty("build").GetInt32();
        }
        catch { return null; }
    }

    /// <summary>
    /// Downloads build <paramref name="build"/> and returns its path, or null if the download failed
    /// or isn't actually newer than this copy (e.g. the release was still uploading).
    /// </summary>
    public static async Task<string?> DownloadAsync(int build)
    {
        try
        {
            Directory.CreateDirectory(AppFolder);
            string dest = Path.Combine(AppFolder, $"GifWallpaper-{build}.exe");
            if (!File.Exists(dest))
            {
                string tmp = dest + ".tmp";
                using (var resp = await Http.GetAsync(Base + "GifWallpaper.exe", HttpCompletionOption.ResponseHeadersRead))
                {
                    resp.EnsureSuccessStatusCode();
                    await using var file = File.Create(tmp);
                    await resp.Content.CopyToAsync(file);
                }
                File.Move(tmp, dest, true);
            }
            int got = FileVersionInfo.GetVersionInfo(dest).FileBuildPart;
            if (got > CurrentBuild) return dest;
            File.Delete(dest);
            return null;
        }
        catch { return null; }
    }

    /// <summary>Starts the new copy, which takes over from this one.</summary>
    public static void Launch(string exe) =>
        Process.Start(new ProcessStartInfo(exe, "--updated") { UseShellExecute = true });

    /// <summary>Removes older downloaded copies (they can't be running: we hold the single-instance lock).</summary>
    public static void CleanOldCopies()
    {
        try
        {
            if (!Directory.Exists(AppFolder)) return;
            string self = Environment.ProcessPath ?? "";
            foreach (var f in Directory.GetFiles(AppFolder, "GifWallpaper-*"))
                if (!string.Equals(f, self, StringComparison.OrdinalIgnoreCase))
                    try { File.Delete(f); } catch { }
        }
        catch { }
    }
}
