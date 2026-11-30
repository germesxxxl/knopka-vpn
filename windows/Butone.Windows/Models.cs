using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace Butone.Windows;

internal enum VpnPhase
{
    Disconnected,
    Connecting,
    Connected,
    Reconnecting,
    Error,
}

internal sealed record ServiceResult(string Name, bool Available, long LatencyMs, string Detail);

internal sealed record VpnSnapshot(
    VpnPhase Phase,
    string Title,
    string Detail = "",
    string? Node = null,
    int? DelayMs = null,
    IReadOnlyList<ServiceResult>? Services = null,
    DateTimeOffset? ConnectedAt = null)
{
    public static VpnSnapshot Off { get; } = new(VpnPhase.Disconnected, "VPN выключен", "Нажмите кнопку, чтобы подключиться");
}

internal sealed record Candidate(string Name, string Provider, int DelayMs, int Pool)
{
    public string Id => $"{Provider}|{Name}";
}

internal sealed record ServerRegion(string Code, string Name)
{
    public static ServerRegion Unknown { get; } = new("", "Страна неизвестна");
}

internal sealed record VerifiedServer(string Id, ServerRegion Region, string? City, string Code, int DelayMs)
{
    private static readonly Regex CountryFlag = new(@"\uD83C[\uDDE6-\uDDFF]\uD83C[\uDDE6-\uDDFF]", RegexOptions.Compiled);
    private static readonly IReadOnlyDictionary<string, string> CountryNames = new Dictionary<string, string>
    {
        ["AT"] = "Австрия", ["BE"] = "Бельгия", ["BG"] = "Болгария", ["CA"] = "Канада",
        ["CH"] = "Швейцария", ["CZ"] = "Чехия", ["DE"] = "Германия", ["DK"] = "Дания",
        ["EE"] = "Эстония", ["ES"] = "Испания", ["FI"] = "Финляндия", ["FR"] = "Франция",
        ["GB"] = "Великобритания", ["GR"] = "Греция", ["HU"] = "Венгрия", ["IE"] = "Ирландия",
        ["IT"] = "Италия", ["JP"] = "Япония", ["KZ"] = "Казахстан", ["LT"] = "Литва",
        ["LV"] = "Латвия", ["NL"] = "Нидерланды", ["NO"] = "Норвегия", ["PL"] = "Польша",
        ["RO"] = "Румыния", ["RU"] = "Россия", ["SE"] = "Швеция", ["SG"] = "Сингапур",
        ["TR"] = "Турция", ["UA"] = "Украина", ["US"] = "США",
    };

    public static VerifiedServer From(Candidate candidate)
    {
        var flag = CountryFlag.Match(candidate.Name);
        var region = ServerRegion.Unknown;
        string? city = null;
        if (flag.Success)
        {
            var iso = new string(new[] { (char)('A' + flag.Value[1] - '\uDDE6'), (char)('A' + flag.Value[3] - '\uDDE6') });
            try
            {
                var country = CountryNames.TryGetValue(iso, out var label) ? label : new RegionInfo(iso).DisplayName;
                region = new ServerRegion(iso, country);
                var location = candidate.Name[(flag.Index + flag.Length)..].Split('|', 2)[0].Replace('，', ',');
                var separator = location.IndexOf(',');
                if (separator >= 0)
                {
                    var value = location[(separator + 1)..].Trim();
                    if (value.Length > 0) city = value[..Math.Min(42, value.Length)];
                }
            }
            catch (ArgumentException)
            {
                // A regional-indicator pair can also represent a non-country label.
            }
        }
        var hash = SHA256.HashData(Encoding.UTF8.GetBytes(candidate.Id));
        var code = $"{(region.Code.Length == 0 ? "SR" : region.Code)}-{Convert.ToHexString(hash.AsSpan(0, 4))}";
        return new VerifiedServer(candidate.Id, region, city, code, candidate.DelayMs);
    }
}

internal sealed record ServerDirectory(
    VpnPhase Phase, IReadOnlyList<VerifiedServer> Servers, string? CurrentId, bool Automatic);

internal sealed record TrafficSnapshot(
    long UploadTotal,
    long DownloadTotal,
    int ActiveProxied,
    int UploadOnlyProxied,
    int StalledDnsConnections);
