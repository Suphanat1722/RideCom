using System.Drawing.Drawing2D;
using NAudio.Wave;

namespace RideComPC;

internal static class Program
{
    [STAThread]
    static void Main()
    {
        ApplicationConfiguration.Initialize();
        Application.Run(new MainForm());
    }
}

internal sealed class HudPanel : Panel
{
    public Color BorderColor { get; set; } = Color.FromArgb(31, 47, 70);
    public Color FillColor { get; set; } = Color.FromArgb(13, 20, 31);
    public int CornerRadius { get; set; } = 14;

    public HudPanel()
    {
        DoubleBuffered = true;
        BackColor = Color.Transparent;
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
        var rect = new Rectangle(0, 0, Width - 1, Height - 1);
        using var path = CreateRoundedPath(rect, CornerRadius);
        using var brush = new SolidBrush(FillColor);
        using var pen = new Pen(BorderColor, 1.2f);
        e.Graphics.FillPath(brush, path);
        e.Graphics.DrawPath(pen, path);
        base.OnPaint(e);
    }

    private static GraphicsPath CreateRoundedPath(Rectangle r, int radius)
    {
        int d = radius * 2;
        var path = new GraphicsPath();
        path.AddArc(r.X, r.Y, d, d, 180, 90);
        path.AddArc(r.Right - d, r.Y, d, d, 270, 90);
        path.AddArc(r.Right - d, r.Bottom - d, d, d, 0, 90);
        path.AddArc(r.X, r.Bottom - d, d, d, 90, 90);
        path.CloseFigure();
        return path;
    }
}

internal sealed class SegmentedLevelMeter : Control
{
    public float LevelFraction { get; set; }
    public float GateFraction { get; set; }
    public bool VoxOpen { get; set; }

    public SegmentedLevelMeter()
    {
        DoubleBuffered = true;
        SetStyle(ControlStyles.SupportsTransparentBackColor, true);
        BackColor = Color.Transparent;
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
        const int segments = 24;
        const int gap = 3;
        float segWidth = (Width - (segments - 1) * gap) / (float)segments;
        int litCount = (int)Math.Round(Math.Clamp(LevelFraction, 0f, 1f) * segments);
        int gateIdx = Math.Clamp((int)Math.Round(GateFraction * (segments - 1)), 0, segments - 1);

        for (int i = 0; i < segments; i++)
        {
            bool isGateMarker = i == gateIdx && GateFraction > 0.02f;
            bool isLit = i < litCount;
            Color c;
            if (isGateMarker) c = Color.FromArgb(255, 184, 0);
            else if (!isLit) c = Color.FromArgb(28, 42, 62);
            else if (i > 19) c = Color.FromArgb(0, 216, 255);
            else if (VoxOpen) c = Color.FromArgb(0, 245, 155);
            else c = Color.FromArgb(59, 130, 246);

            using var brush = new SolidBrush(c);
            float x = i * (segWidth + gap);
            e.Graphics.FillRectangle(brush, x, 0, segWidth, Height);
        }
    }
}

public sealed class MainForm : Form
{
    private static readonly Color BgDeep = Color.FromArgb(5, 8, 13);
    private static readonly Color PanelBg = Color.FromArgb(13, 20, 31);
    private static readonly Color PanelBorder = Color.FromArgb(31, 47, 70);
    private static readonly Color NeonEmerald = Color.FromArgb(0, 245, 155);
    private static readonly Color NeonCyan = Color.FromArgb(0, 216, 255);
    private static readonly Color NeonAmber = Color.FromArgb(255, 184, 0);
    private static readonly Color NeonCrimson = Color.FromArgb(255, 59, 92);
    private static readonly Color TextMuted = Color.FromArgb(138, 155, 178);

    private readonly RideComEngine _engine = new();

    private readonly Label _localIpLabel = new();
    private readonly ComboBox _micBox = new();
    private readonly ComboBox _spkBox = new();
    private readonly TextBox _peerIpBox = new();
    private readonly Button _connectBtn = new();
    private readonly Button _muteBtn = new();
    private readonly Button _beepBtn = new();
    private readonly HudPanel _statusCard = new();
    private readonly Label _statusLabel = new();
    private readonly Label _musicBadge = new();
    private readonly Label _rttValue = new();
    private readonly Label _lossValue = new();
    private readonly Label _bufValue = new();
    private readonly SegmentedLevelMeter _levelMeter = new();
    private readonly TrackBar _voxSlider = new();
    private readonly Label _voxLabel = new();
    private readonly ComboBox _bufBox = new();
    private readonly TrackBar _volSlider = new();
    private readonly Label _volLabel = new();

    public MainForm()
    {
        Text = "RideCom HUD Cockpit — Windows PC (v1.2.8)";
        ClientSize = new Size(468, 668);
        FormBorderStyle = FormBorderStyle.FixedSingle;
        MaximizeBox = false;
        StartPosition = FormStartPosition.CenterScreen;
        BackColor = BgDeep;
        ForeColor = Color.White;
        Font = new Font("Segoe UI", 9.5f);
        try { Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath); } catch { }

        int y = 16;

        // Top HUD Header
        var title = new Label
        {
            Text = "RIDECOM HUD COCKPIT",
            Font = new Font("Segoe UI", 14f, FontStyle.Bold),
            ForeColor = Color.White,
            Location = new Point(20, y),
            AutoSize = true
        };
        Controls.Add(title);

        var badge = new Label
        {
            Text = "v1.2.8 • DUAL-STREAM 48kHz",
            Font = new Font("Segoe UI", 8.5f, FontStyle.Bold),
            ForeColor = NeonCyan,
            Location = new Point(250, y + 5),
            AutoSize = true
        };
        Controls.Add(badge);
        y += 28;

        var ips = RideComEngine.GetLocalIpv4Addresses();
        _localIpLabel.Text = "LOCAL IP • " + (ips.Count > 0 ? string.Join("  |  ", ips.Take(2)) : "Offline");
        _localIpLabel.Font = new Font("Segoe UI", 9f, FontStyle.Bold);
        _localIpLabel.ForeColor = ips.Count > 0 ? NeonEmerald : NeonCrimson;
        _localIpLabel.Location = new Point(20, y);
        _localIpLabel.Size = new Size(428, 20);
        Controls.Add(_localIpLabel);
        y += 28;

        // Status & Telemetry HUD Card
        _statusCard.Location = new Point(20, y);
        _statusCard.Size = new Size(428, 92);
        _statusCard.FillColor = PanelBg;
        _statusCard.BorderColor = PanelBorder;

        _statusLabel.Text = "STANDBY • READY FOR AUTO-LINK (:50000)";
        _statusLabel.Font = new Font("Segoe UI", 10f, FontStyle.Bold);
        _statusLabel.ForeColor = NeonAmber;
        _statusLabel.Location = new Point(14, 12);
        _statusLabel.Size = new Size(305, 20);
        _statusCard.Controls.Add(_statusLabel);

        _musicBadge.Text = "MUSIC LIVE";
        _musicBadge.Font = new Font("Segoe UI", 8f, FontStyle.Bold);
        _musicBadge.ForeColor = NeonCyan;
        _musicBadge.Location = new Point(332, 14);
        _musicBadge.AutoSize = true;
        _musicBadge.Visible = false;
        _statusCard.Controls.Add(_musicBadge);

        _statusCard.Controls.Add(MakeCaption("PING (RTT)", 26, 44));
        _rttValue.Text = "0 ms";
        _rttValue.Font = new Font("Segoe UI", 11f, FontStyle.Bold);
        _rttValue.ForeColor = Color.White;
        _rttValue.Location = new Point(26, 60);
        _rttValue.AutoSize = true;
        _statusCard.Controls.Add(_rttValue);

        _statusCard.Controls.Add(MakeCaption("PACKET LOSS", 168, 44));
        _lossValue.Text = "0.0%";
        _lossValue.Font = new Font("Segoe UI", 11f, FontStyle.Bold);
        _lossValue.ForeColor = NeonEmerald;
        _lossValue.Location = new Point(168, 60);
        _lossValue.AutoSize = true;
        _statusCard.Controls.Add(_lossValue);

        _statusCard.Controls.Add(MakeCaption("JITTER BUF", 316, 44));
        _bufValue.Text = "60 ms";
        _bufValue.Font = new Font("Segoe UI", 11f, FontStyle.Bold);
        _bufValue.ForeColor = NeonCyan;
        _bufValue.Location = new Point(316, 60);
        _bufValue.AutoSize = true;
        _statusCard.Controls.Add(_bufValue);

        Controls.Add(_statusCard);
        y += 104;

        // Primary Action Bar
        _connectBtn.Text = "START AUTO-INTERCOM";
        _connectBtn.Location = new Point(20, y);
        _connectBtn.Size = new Size(274, 46);
        _connectBtn.BackColor = NeonEmerald;
        _connectBtn.ForeColor = Color.FromArgb(0, 31, 16);
        _connectBtn.FlatStyle = FlatStyle.Flat;
        _connectBtn.FlatAppearance.BorderSize = 0;
        _connectBtn.Font = new Font("Segoe UI", 10.5f, FontStyle.Bold);
        _connectBtn.Click += OnConnectClick;
        Controls.Add(_connectBtn);

        _muteBtn.Text = "MUTE MIC";
        _muteBtn.Location = new Point(304, y);
        _muteBtn.Size = new Size(144, 46);
        _muteBtn.BackColor = PanelBg;
        _muteBtn.ForeColor = Color.White;
        _muteBtn.FlatStyle = FlatStyle.Flat;
        _muteBtn.FlatAppearance.BorderColor = PanelBorder;
        _muteBtn.Font = new Font("Segoe UI", 9.5f, FontStyle.Bold);
        _muteBtn.Enabled = false;
        _muteBtn.Click += OnMuteClick;
        Controls.Add(_muteBtn);
        y += 54;

        _beepBtn.Text = "SEND 440Hz TEST TONE TO RIDER";
        _beepBtn.Location = new Point(20, y);
        _beepBtn.Size = new Size(428, 34);
        _beepBtn.BackColor = Color.FromArgb(19, 34, 56);
        _beepBtn.ForeColor = NeonCyan;
        _beepBtn.FlatStyle = FlatStyle.Flat;
        _beepBtn.FlatAppearance.BorderColor = Color.FromArgb(0, 120, 165);
        _beepBtn.Font = new Font("Segoe UI", 9f, FontStyle.Bold);
        _beepBtn.Enabled = false;
        _beepBtn.Click += (_, _) => _engine.SendTestTone();
        Controls.Add(_beepBtn);
        y += 46;

        // VOX & Segmented LED Level Card
        var voxCard = new HudPanel
        {
            Location = new Point(20, y),
            Size = new Size(428, 108),
            FillColor = PanelBg,
            BorderColor = PanelBorder
        };

        _voxLabel.Text = "VOX GATE • -46 dB  (Slide left to -70 dB for Always-Open)";
        _voxLabel.Font = new Font("Segoe UI", 9f, FontStyle.Bold);
        _voxLabel.ForeColor = Color.White;
        _voxLabel.Location = new Point(14, 12);
        _voxLabel.Size = new Size(400, 18);
        voxCard.Controls.Add(_voxLabel);

        _levelMeter.Location = new Point(14, 36);
        _levelMeter.Size = new Size(400, 12);
        _levelMeter.GateFraction = (-46f + 70f) / 70f;
        voxCard.Controls.Add(_levelMeter);

        _voxSlider.Location = new Point(10, 54);
        _voxSlider.Size = new Size(408, 42);
        _voxSlider.BackColor = PanelBg;
        _voxSlider.Minimum = -70;
        _voxSlider.Maximum = -10;
        _voxSlider.Value = -46;
        _voxSlider.TickFrequency = 10;
        _voxSlider.ValueChanged += (_, _) =>
        {
            _engine.VoxThresholdDb = _voxSlider.Value;
            _levelMeter.GateFraction = _voxSlider.Value <= -68 ? 0f : (_voxSlider.Value + 70f) / 70f;
            _levelMeter.Invalidate();
            _voxLabel.Text = _voxSlider.Value <= -68
                ? "VOX GATE • ALWAYS OPEN (Continuous Mic)"
                : $"VOX GATE • {_voxSlider.Value} dB";
        };
        voxCard.Controls.Add(_voxSlider);

        Controls.Add(voxCard);
        y += 120;

        // Audio Devices & Direct IP Card
        var devCard = new HudPanel
        {
            Location = new Point(20, y),
            Size = new Size(428, 240),
            FillColor = PanelBg,
            BorderColor = PanelBorder
        };

        int dy = 12;
        devCard.Controls.Add(MakeCaption("MICROPHONE INPUT", 14, dy));
        dy += 18;
        _micBox.Location = new Point(14, dy);
        _micBox.Size = new Size(400, 28);
        _micBox.BackColor = BgDeep;
        _micBox.ForeColor = Color.White;
        _micBox.FlatStyle = FlatStyle.Flat;
        _micBox.DropDownStyle = ComboBoxStyle.DropDownList;
        devCard.Controls.Add(_micBox);
        dy += 36;

        devCard.Controls.Add(MakeCaption("SPEAKER / HEADSET OUTPUT", 14, dy));
        dy += 18;
        _spkBox.Location = new Point(14, dy);
        _spkBox.Size = new Size(400, 28);
        _spkBox.BackColor = BgDeep;
        _spkBox.ForeColor = Color.White;
        _spkBox.FlatStyle = FlatStyle.Flat;
        _spkBox.DropDownStyle = ComboBoxStyle.DropDownList;
        PopulateDevices();
        devCard.Controls.Add(_spkBox);
        dy += 36;

        devCard.Controls.Add(MakeCaption("DIRECT RIDER IP (OPTIONAL — BLANK = AUTO-BROADCAST)", 14, dy));
        dy += 18;
        _peerIpBox.Location = new Point(14, dy);
        _peerIpBox.Size = new Size(400, 26);
        _peerIpBox.BackColor = BgDeep;
        _peerIpBox.ForeColor = Color.White;
        _peerIpBox.BorderStyle = BorderStyle.FixedSingle;
        _peerIpBox.PlaceholderText = "Leave blank for Auto-Discovery or type 192.168.x.x";
        devCard.Controls.Add(_peerIpBox);
        dy += 36;

        devCard.Controls.Add(MakeCaption("JITTER PROFILE", 14, dy));
        _bufBox.Location = new Point(14, dy + 18);
        _bufBox.Size = new Size(185, 28);
        _bufBox.BackColor = BgDeep;
        _bufBox.ForeColor = Color.White;
        _bufBox.FlatStyle = FlatStyle.Flat;
        _bufBox.DropDownStyle = ComboBoxStyle.DropDownList;
        _bufBox.Items.AddRange(new object[] { "40 ms (Ultra-Low)", "60 ms (Balanced)", "100 ms (Stable)" });
        _bufBox.SelectedIndex = 1;
        _bufBox.SelectedIndexChanged += (_, _) => _engine.SetBufferFrames(SelectedBufferFrames());
        devCard.Controls.Add(_bufBox);

        _volLabel.Text = "OUTPUT VOL • 75%";
        _volLabel.Font = new Font("Segoe UI", 8f, FontStyle.Bold);
        _volLabel.ForeColor = NeonCyan;
        _volLabel.Location = new Point(218, dy);
        _volLabel.Size = new Size(190, 16);
        devCard.Controls.Add(_volLabel);

        _volSlider.Location = new Point(212, dy + 14);
        _volSlider.Size = new Size(204, 38);
        _volSlider.BackColor = PanelBg;
        _volSlider.Minimum = 0;
        _volSlider.Maximum = 100;
        _volSlider.Value = 75;
        _volSlider.TickFrequency = 25;
        _volSlider.ValueChanged += (_, _) =>
        {
            _volLabel.Text = $"OUTPUT VOL • {_volSlider.Value}%";
            _engine.SetOutputVolume(_volSlider.Value / 100f);
        };
        devCard.Controls.Add(_volSlider);

        Controls.Add(devCard);

        _engine.StatusUpdated += OnStatusUpdated;
        FormClosing += (_, _) => _engine.Dispose();
    }

    private int SelectedBufferFrames() => _bufBox.SelectedIndex switch
    {
        0 => 2,
        2 => 5,
        _ => 3
    };

    private static Label MakeCaption(string text, int x, int y) => new()
    {
        Text = text,
        Font = new Font("Segoe UI", 8f, FontStyle.Bold),
        Location = new Point(x, y),
        AutoSize = true,
        ForeColor = TextMuted
    };

    private void PopulateDevices()
    {
        _micBox.Items.Clear();
        if (WaveInEvent.DeviceCount == 0)
        {
            _micBox.Items.Add("(No Microphone — Listen Only)");
        }
        else
        {
            for (int i = 0; i < WaveInEvent.DeviceCount; i++)
            {
                _micBox.Items.Add(WaveInEvent.GetCapabilities(i).ProductName);
            }
        }
        _micBox.SelectedIndex = 0;

        _spkBox.Items.Clear();
        if (WaveOut.DeviceCount == 0)
        {
            _spkBox.Items.Add("(No Speaker Detected)");
        }
        else
        {
            for (int i = 0; i < WaveOut.DeviceCount; i++)
            {
                _spkBox.Items.Add(WaveOut.GetCapabilities(i).ProductName);
            }
        }
        _spkBox.SelectedIndex = 0;
    }

    private void OnConnectClick(object? sender, EventArgs e)
    {
        if (_engine.Active)
        {
            _engine.Stop();
            _connectBtn.Text = "START AUTO-INTERCOM";
            _connectBtn.BackColor = NeonEmerald;
            _connectBtn.ForeColor = Color.FromArgb(0, 31, 16);
            _muteBtn.Enabled = false;
            _beepBtn.Enabled = false;
            return;
        }

        try
        {
            int micIdx = WaveInEvent.DeviceCount > 0 ? Math.Max(0, _micBox.SelectedIndex) : -1;
            int spkIdx = WaveOut.DeviceCount > 0 ? Math.Max(0, _spkBox.SelectedIndex) : -1;
            _engine.Start(_peerIpBox.Text, micIdx, spkIdx, SelectedBufferFrames(), _volSlider.Value / 100f);
            _connectBtn.Text = "END RIDE INTERCOM";
            _connectBtn.BackColor = NeonCrimson;
            _connectBtn.ForeColor = Color.White;
            _muteBtn.Enabled = micIdx >= 0;
            _beepBtn.Enabled = true;
        }
        catch (Exception ex)
        {
            MessageBox.Show($"Failed to start:\n{ex.Message}", "RideCom PC", MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
    }

    private void OnMuteClick(object? sender, EventArgs e)
    {
        _engine.Muted = !_engine.Muted;
        _muteBtn.Text = _engine.Muted ? "MIC MUTED" : "MUTE MIC";
        _muteBtn.BackColor = _engine.Muted ? NeonCrimson : PanelBg;
    }

    private void OnStatusUpdated(RideComStatus s)
    {
        if (IsDisposed || !IsHandleCreated) return;
        try
        {
            BeginInvoke(() =>
            {
                if (IsDisposed) return;
                if (!s.Active)
                {
                    _statusLabel.Text = "STANDBY • READY FOR AUTO-LINK (:50000)";
                    _statusLabel.ForeColor = TextMuted;
                    _statusCard.BorderColor = PanelBorder;
                    _musicBadge.Visible = false;
                    _levelMeter.LevelFraction = 0f;
                    _levelMeter.VoxOpen = false;
                    _levelMeter.Invalidate();
                    _statusCard.Invalidate();
                    return;
                }

                if (s.PeerConnected)
                {
                    string name = string.IsNullOrEmpty(s.PeerName) ? s.PeerIp : s.PeerName;
                    _statusLabel.Text = $"LINKED • {name} ({s.PeerIp})";
                    _statusLabel.ForeColor = NeonEmerald;
                    _statusCard.BorderColor = NeonEmerald;
                }
                else
                {
                    _statusLabel.Text = string.IsNullOrEmpty(s.PeerIp)
                        ? "AUTO-SCANNING SUBNET ON UDP :50000..."
                        : $"CALLING {s.PeerIp}:50000...";
                    _statusLabel.ForeColor = NeonAmber;
                    _statusCard.BorderColor = NeonAmber;
                }

                _musicBadge.Visible = s.RemoteMusicActive;
                _rttValue.Text = $"{s.RttMs} ms";
                _rttValue.ForeColor = s.RttMs is > 0 and <= 60 ? NeonEmerald : Color.White;
                _lossValue.Text = $"{s.PacketLossPct:F1}%";
                _lossValue.ForeColor = s.PacketLossPct < 3f ? NeonEmerald : NeonAmber;
                _bufValue.Text = $"{s.BufferDepthMs} ms";

                _levelMeter.LevelFraction = Math.Clamp((s.InputLevelDb + 70f) / 70f, 0f, 1f);
                _levelMeter.VoxOpen = s.VoxOpen;
                _levelMeter.Invalidate();
                _statusCard.Invalidate();
            });
        }
        catch { }
    }
}
