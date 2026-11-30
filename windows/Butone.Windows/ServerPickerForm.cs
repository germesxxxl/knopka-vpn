using System.Globalization;

namespace Butone.Windows;

internal sealed class ServerPickerForm : Form
{
    private sealed record PickerRow(string Id, string Title, string Detail, string Ping, ServerRegion Region);

    private static readonly StringComparer CountryOrder = StringComparer.Create(CultureInfo.GetCultureInfo("ru-RU"), ignoreCase: true);
    private readonly Func<ServerDirectory> _read;
    private readonly Func<string, Task<string?>> _choose;
    private readonly Action _useAuto;
    private readonly Label _current = Caption();
    private readonly Label _message = Caption();
    private readonly Label _heading = Caption();
    private readonly Button _back = MainForm.MakeAction("‹ Все страны");
    private readonly Button _auto = MainForm.MakeAction("Авто");
    private readonly DataGridView _grid = new();
    private readonly System.Windows.Forms.Timer _refresh = new() { Interval = 1000 };
    private readonly Dictionary<string, Image?> _flags = new(StringComparer.Ordinal);
    private ServerRegion? _region;
    private PickerRow[] _rows = [];
    private string? _feedback;
    private bool _busy;

    public ServerPickerForm(Func<ServerDirectory> read, Func<string, Task<string?>> choose, Action useAuto)
    {
        _read = read;
        _choose = choose;
        _useAuto = useAuto;
        Text = "Проверенные серверы · butone";
        Name = "serverPicker";
        BackColor = MainForm.BackgroundTop;
        ForeColor = Color.White;
        StartPosition = FormStartPosition.CenterParent;
        ShowInTaskbar = false;
        MinimizeBox = false;
        ClientSize = new Size(488, 452);
        MinimumSize = new Size(386, 330);
        Font = new Font("Segoe UI", 10f);
        AutoScaleDimensions = new SizeF(96, 96);
        AutoScaleMode = AutoScaleMode.Dpi;

        var layout = new TableLayoutPanel
        {
            Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 4, Padding = new Padding(14),
        };
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 114));
        layout.RowStyles.Add(new RowStyle(SizeType.Absolute, 49));
        layout.RowStyles.Add(new RowStyle(SizeType.Absolute, 40));
        layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
        layout.RowStyles.Add(new RowStyle(SizeType.Absolute, 48));
        layout.Controls.Add(_current, 0, 0);
        layout.Controls.Add(_auto, 1, 0);
        layout.Controls.Add(_back, 1, 1);
        _heading.ForeColor = Color.White;
        _heading.Font = new Font(Font, FontStyle.Bold);
        layout.Controls.Add(_heading, 0, 1);

        ConfigureList();
        layout.Controls.Add(_grid, 0, 2);
        layout.SetColumnSpan(_grid, 2);
        layout.Controls.Add(_message, 0, 3);
        var close = MainForm.MakeAction("Закрыть");
        close.DialogResult = DialogResult.Cancel;
        CancelButton = close;
        layout.Controls.Add(close, 1, 3);
        Controls.Add(layout);

        _back.Click += (_, _) =>
        {
            _region = null;
            _feedback = null;
            RefreshDirectory();
            _grid.Focus();
        };
        _auto.Click += (_, _) =>
        {
            _useAuto();
            _feedback = null;
            RefreshDirectory();
        };
        _refresh.Tick += (_, _) => RefreshDirectory();
        Shown += (_, _) => RefreshDirectory();
        RefreshDirectory();
        _refresh.Start();
    }

    private void ConfigureList()
    {
        _grid.Name = "serverRows";
        _grid.Dock = DockStyle.Fill;
        _grid.BackgroundColor = MainForm.PanelColor;
        _grid.BorderStyle = BorderStyle.None;
        _grid.GridColor = MainForm.BackgroundTop;
        _grid.ColumnHeadersVisible = false;
        _grid.RowHeadersVisible = false;
        _grid.AllowUserToAddRows = false;
        _grid.AllowUserToDeleteRows = false;
        _grid.AllowUserToResizeRows = false;
        _grid.AllowUserToResizeColumns = false;
        _grid.ReadOnly = true;
        _grid.MultiSelect = false;
        _grid.SelectionMode = DataGridViewSelectionMode.FullRowSelect;
        _grid.AutoSizeColumnsMode = DataGridViewAutoSizeColumnsMode.Fill;
        _grid.AutoSizeRowsMode = DataGridViewAutoSizeRowsMode.AllCellsExceptHeaders;
        _grid.DefaultCellStyle = new DataGridViewCellStyle
        {
            BackColor = MainForm.PanelColor, ForeColor = Color.White,
            SelectionBackColor = Color.FromArgb(35, 71, 57), SelectionForeColor = Color.White,
            Padding = new Padding(8, 6, 8, 6),
        };
        var flag = new DataGridViewImageColumn { ImageLayout = DataGridViewImageCellLayout.Zoom, FillWeight = 15, MinimumWidth = 45 };
        flag.DefaultCellStyle.NullValue = null;
        var title = new DataGridViewTextBoxColumn { FillWeight = 62, MinimumWidth = 110 };
        title.DefaultCellStyle.WrapMode = DataGridViewTriState.True;
        var ping = new DataGridViewTextBoxColumn { FillWeight = 23, MinimumWidth = 83 };
        ping.DefaultCellStyle.Alignment = DataGridViewContentAlignment.MiddleRight;
        _grid.Columns.AddRange(flag, title, ping);
        _grid.CellClick += async (_, e) => await OpenRowAsync(e.RowIndex);
        _grid.KeyDown += async (_, e) =>
        {
            if (e.KeyCode is not (Keys.Enter or Keys.Space)) return;
            e.SuppressKeyPress = true;
            await OpenRowAsync(_grid.CurrentCell?.RowIndex ?? -1);
        };
    }

    private void RefreshDirectory()
    {
        var directory = _read();
        var connected = directory.Phase == VpnPhase.Connected;
        var current = directory.Servers.FirstOrDefault(server => server.Id == directory.CurrentId);
        _current.Text = current is null
            ? "Проверенные серверы"
            : $"Подключено · {(current.Region.Code.Length == 0 ? current.Code : current.Region.Name + (current.City is null ? "" : $" · {current.City}"))}";
        _auto.Text = directory.Automatic ? "Авто ✓" : "Авто";
        _auto.Enabled = connected && !_busy;
        _back.Visible = _region is not null;
        _heading.Text = _region?.Name ?? "Страны";
        var rows = _region is null
            ? directory.Servers.GroupBy(server => server.Region)
                .OrderBy(group => group.Key.Code.Length == 0)
                .ThenBy(group => group.Key.Name, CountryOrder)
                .Select(group => new PickerRow(group.Key.Code, group.Key.Name, ServerCount(group.Count()),
                    $"от {group.Min(server => server.DelayMs)} мс", group.Key)).ToArray()
            : directory.Servers.Where(server => server.Region == _region)
                .OrderBy(server => server.DelayMs).ThenBy(server => server.Code, StringComparer.Ordinal)
                .Select(server => new PickerRow(server.Id, server.City ?? $"Сервер {server.Code}",
                    server.Id == directory.CurrentId ? $"{server.Code} · Подключено" : server.City is null ? "" : server.Code,
                    $"{server.DelayMs} мс", server.Region)).ToArray();

        _message.Text = _busy ? "Проверяем выбранный сервер…" : _feedback ?? (rows.Length > 0 ? "" : directory.Phase switch
        {
            VpnPhase.Disconnected or VpnPhase.Error => "Включите VPN, чтобы проверить серверы.",
            _ => "Проверяем серверы в текущей сети…",
        });
        if (_rows.SequenceEqual(rows)) return;
        var picked = _grid.CurrentCell?.RowIndex is { } index && index < _rows.Length ? _rows[index].Id : null;
        _rows = rows;
        _grid.Columns[0].Visible = _region is null;
        _grid.Rows.Clear();
        foreach (var row in _rows)
            _grid.Rows.Add(_region is null ? GetFlag(row.Region.Code) : null,
                row.Detail.Length == 0 ? row.Title : $"{row.Title}{Environment.NewLine}{row.Detail}", row.Ping);
        var restore = Array.FindIndex(_rows, row => row.Id == picked);
        if (restore >= 0) _grid.CurrentCell = _grid.Rows[restore].Cells[1];
        else _grid.ClearSelection();
    }

    internal async Task OpenRowAsync(int index)
    {
        if (_busy || index < 0 || index >= _rows.Length) return;
        var row = _rows[index];
        _feedback = null;
        if (_region is null)
        {
            _region = row.Region;
            RefreshDirectory();
            return;
        }
        _busy = true;
        RefreshDirectory();
        _feedback = await _choose(row.Id);
        _busy = false;
        if (!IsDisposed) RefreshDirectory();
    }

    private Image? GetFlag(string code)
    {
        if (code.Length == 0) return null;
        if (_flags.TryGetValue(code, out var image)) return image;
        var path = Path.Combine(AppContext.BaseDirectory, "bundle", "flags", code.ToLowerInvariant() + ".png");
        try { image = File.Exists(path) ? Image.FromFile(path) : null; }
        catch (ArgumentException) { image = null; }
        _flags[code] = image;
        return image;
    }

    private static Label Caption() => new()
    {
        Dock = DockStyle.Fill, TextAlign = ContentAlignment.MiddleLeft, AutoEllipsis = true, ForeColor = MainForm.TextDim,
    };

    private static string ServerCount(int count) => $"{count} " + (count % 100 is >= 11 and <= 14
        ? "серверов" : (count % 10) switch { 1 => "сервер", 2 or 3 or 4 => "сервера", _ => "серверов" });

    protected override void Dispose(bool disposing)
    {
        if (disposing) _refresh.Dispose();
        base.Dispose(disposing);
        if (disposing)
        {
            foreach (var image in _flags.Values) image?.Dispose();
            _flags.Clear();
        }
    }
}
