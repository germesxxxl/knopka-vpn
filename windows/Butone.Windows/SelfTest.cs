using System.Diagnostics;
using System.Text;

namespace Butone.Windows;

internal static class SelfTest
{
    public static int Run()
    {
        var logPath = Path.Combine(Path.GetTempPath(), "butone-self-test.log");
        var workDirectory = Path.Combine(Path.GetTempPath(), "butone-self-test-" + Guid.NewGuid().ToString("N"));
        try
        {
            VerifyWindowsUi();
            Directory.CreateDirectory(Path.Combine(workDirectory, "providers"));
            Directory.CreateDirectory(Path.Combine(workDirectory, "rules"));
            foreach (var provider in ConfigBuilder.ProviderNames)
            {
                File.Copy(
                    Path.Combine(AppContext.BaseDirectory, "bundle", "providers", provider + ".yaml"),
                    Path.Combine(workDirectory, "providers", provider + ".yaml"));
            }
            foreach (var rule in new[] { "category-ru.mrs", "geoip-ru.mrs" })
            {
                File.Copy(
                    Path.Combine(AppContext.BaseDirectory, "bundle", "rules", rule),
                    Path.Combine(workDirectory, "rules", rule));
            }

            var configPath = Path.Combine(workDirectory, "config.yaml");
            File.WriteAllText(configPath, ConfigBuilder.Build("self-test-secret"), new UTF8Encoding(false));
            var corePath = Path.Combine(AppContext.BaseDirectory, "mihomo.exe");
            using var process = new Process
            {
                StartInfo = new ProcessStartInfo
                {
                    FileName = corePath,
                    Arguments = $"-t -d \"{workDirectory}\" -f \"{configPath}\"",
                    WorkingDirectory = workDirectory,
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true,
                },
            };
            process.Start();
            var output = process.StandardOutput.ReadToEndAsync();
            var error = process.StandardError.ReadToEndAsync();
            if (!process.WaitForExit(60_000))
            {
                process.Kill(entireProcessTree: true);
                throw new TimeoutException("Mihomo config test timed out");
            }
            Task.WaitAll(output, error);
            File.WriteAllText(logPath, "Windows layout and server picker passed." + Environment.NewLine +
                output.Result + Environment.NewLine + error.Result);
            return process.ExitCode;
        }
        catch (Exception error)
        {
            File.WriteAllText(logPath, error.ToString());
            return 1;
        }
        finally
        {
            try { Directory.Delete(workDirectory, recursive: true); } catch { }
        }
    }

    private static void VerifyWindowsUi()
    {
        using var main = new MainForm(showTray: false)
        {
            ShowInTaskbar = false, StartPosition = FormStartPosition.Manual, Location = new Point(-32000, -32000),
        };
        main.Show();
        foreach (var size in new[] { new Size(430, 405), new Size(870, 720), new Size(510, 585), new Size(430, 405) })
        {
            main.ClientSize = size;
            main.PerformLayout();
            var power = main.Controls.Find("powerButton", true).Single();
            var host = power.Parent!;
            var header = main.Controls.Find("headerLayout", true).Single();
            var viewport = (Panel)main.Controls.Find("contentViewport", true).Single();
            var actions = main.Controls.Find("actionsLayout", true).Single();
            if (Math.Abs((power.Left + power.Right) - host.ClientSize.Width) > 4 ||
                power.Left < 0 || power.Right > host.ClientSize.Width ||
                header.Controls[0].Bounds.IntersectsWith(header.Controls[1].Bounds) ||
                actions.Bottom > main.ClientSize.Height ||
                actions.Controls[0].Bounds.IntersectsWith(actions.Controls[1].Bounds) ||
                (size.Height == 405 && !viewport.VerticalScroll.Visible))
                throw new InvalidOperationException($"Main window layout failed at {size}");
        }
        main.Hide();

        var candidates = new[]
        {
            new Candidate("Node 1 | 🇫🇮 Finland, Helsinki | label", "main", 85, 0),
            new Candidate("Node 2 | 🇫🇮 Finland, Helsinki | label", "main", 42, 0),
            new Candidate("Node 3 | 🇳🇱 Netherlands, Amsterdam", "main", 38, 0),
            new Candidate("Anycast-IP", "reserve", 32, 1),
        };
        var servers = candidates.Select(VerifiedServer.From).ToArray();
        string? picked = null;
        using var picker = new ServerPickerForm(
            () => new ServerDirectory(VpnPhase.Connected, servers, servers[0].Id, true),
            id => { picked = id; return Task.FromResult<string?>(null); },
            () => { });
        var grid = (DataGridView)picker.Controls.Find("serverRows", true).Single();
        if (grid.Rows.Count != 3 || grid.Rows[0].Cells[0].Value is not Image ||
            grid.Rows[2].Cells[1].Value?.ToString()?.StartsWith("Страна неизвестна", StringComparison.Ordinal) != true)
            throw new InvalidOperationException("Country list did not render verified groups and flags");
        picker.OpenRowAsync(1).GetAwaiter().GetResult();
        if (grid.Rows.Count != 2 || !Equals(grid.Rows[0].Cells[2].Value, "42 мс") || servers[0].Code == servers[1].Code)
            throw new InvalidOperationException("Servers were not sorted by latency with distinct codes");
        picker.OpenRowAsync(0).GetAwaiter().GetResult();
        if (picked != servers[1].Id)
            throw new InvalidOperationException("Server picker activated the wrong profile");
    }
}
