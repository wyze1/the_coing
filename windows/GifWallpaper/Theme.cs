using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;
using Microsoft.Win32;

namespace GifWallpaper;

/// <summary>
/// Modern look shared by the Settings window and the tray menu: follows Windows light/dark mode,
/// rounded corners (Windows 11), pill buttons and a soft accent color.
/// </summary>
internal static class Theme
{
    public static readonly bool Dark = IsDark();

    public static readonly Color Bg = Dark ? Color.FromArgb(32, 32, 36) : Color.FromArgb(243, 243, 247);
    public static readonly Color Surface = Dark ? Color.FromArgb(44, 44, 50) : Color.White;
    public static readonly Color Text = Dark ? Color.FromArgb(236, 236, 240) : Color.FromArgb(28, 28, 34);
    public static readonly Color SubText = Dark ? Color.FromArgb(160, 162, 174) : Color.FromArgb(104, 108, 122);
    public static readonly Color Accent = Dark ? Color.FromArgb(169, 168, 255) : Color.FromArgb(88, 86, 214);
    public static readonly Color OnAccent = Dark ? Color.FromArgb(23, 22, 92) : Color.White;
    public static readonly Color Tonal = Dark ? Color.FromArgb(58, 60, 76) : Color.FromArgb(232, 232, 248);
    public static readonly Color TonalHover = Dark ? Color.FromArgb(72, 75, 96) : Color.FromArgb(218, 218, 242);
    public static readonly Color TonalPressed = Dark ? Color.FromArgb(86, 90, 116) : Color.FromArgb(204, 204, 236);
    public static readonly Color OnTonal = Dark ? Color.FromArgb(222, 221, 255) : Color.FromArgb(44, 42, 122);
    public static readonly Color Divider = Dark ? Color.FromArgb(64, 64, 72) : Color.FromArgb(226, 226, 234);

    private static bool IsDark()
    {
        try
        {
            using var k = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize");
            return k?.GetValue("AppsUseLightTheme") is int v && v == 0;
        }
        catch { return false; }
    }

    /// <summary>Windows 11's font if present, else Segoe UI.</summary>
    public static Font UiFont(float size, FontStyle style = FontStyle.Regular)
    {
        foreach (var name in new[] { "Segoe UI Variable Text", "Segoe UI" })
        {
            using var f = new Font(name, size, style);
            if (f.Name == name) return new Font(name, size, style);
        }
        return new Font(FontFamily.GenericSansSerif, size, style);
    }

    public static Font HeadingFont(float size) =>
        new Font(UiFont(size).FontFamily.Name.StartsWith("Segoe UI Variable") ? "Segoe UI Variable Display" : "Segoe UI Semibold",
            size, FontStyle.Bold);

    // ---- Window chrome (Windows 11: rounded corners; dark title bar in dark mode)

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int value, int size);

    public static void RoundCorners(IntPtr hwnd, bool small = false)
    {
        int pref = small ? 3 /*ROUNDSMALL*/ : 2 /*ROUND*/;
        try { DwmSetWindowAttribute(hwnd, 33 /*DWMWA_WINDOW_CORNER_PREFERENCE*/, ref pref, sizeof(int)); } catch { }
    }

    public static void StyleWindow(Form f)
    {
        f.BackColor = Bg;
        f.ForeColor = Text;
        f.HandleCreated += (_, _) =>
        {
            int dark = Dark ? 1 : 0;
            try { DwmSetWindowAttribute(f.Handle, 20 /*DWMWA_USE_IMMERSIVE_DARK_MODE*/, ref dark, sizeof(int)); } catch { }
            RoundCorners(f.Handle);
        };
    }

    /// <summary>Colors every child control to match the theme.</summary>
    public static void Apply(Control root)
    {
        foreach (Control c in root.Controls)
        {
            switch (c)
            {
                case RoundButton: break; // paints itself
                case ComboBox cb:
                    cb.FlatStyle = FlatStyle.Flat;
                    cb.BackColor = Tonal;
                    cb.ForeColor = OnTonal;
                    break;
                case PointPicker: break;
                default:
                    c.ForeColor = c.ForeColor == SystemColors.GrayText ? SubText : Text;
                    if (c is not TrackBar) c.BackColor = Color.Transparent;
                    else c.BackColor = Bg;
                    break;
            }
            Apply(c);
        }
    }

    public static GraphicsPath RoundRect(RectangleF r, float radius)
    {
        float d = Math.Min(radius * 2, Math.Min(r.Width, r.Height));
        var p = new GraphicsPath();
        p.AddArc(r.X, r.Y, d, d, 180, 90);
        p.AddArc(r.Right - d, r.Y, d, d, 270, 90);
        p.AddArc(r.Right - d, r.Bottom - d, d, d, 0, 90);
        p.AddArc(r.X, r.Bottom - d, d, d, 90, 90);
        p.CloseFigure();
        return p;
    }

    /// <summary>Gives a tray menu (and its submenus) the theme's colors and rounded corners.</summary>
    public static void StyleMenu(ToolStripDropDown menu)
    {
        menu.Renderer = new MenuRenderer();
        menu.Font = UiFont(10f);
        menu.BackColor = Surface;
        menu.ForeColor = Text;
        menu.Padding = new Padding(4, 6, 4, 6);
        menu.HandleCreated += (_, _) => RoundCorners(menu.Handle);
        if (menu.IsHandleCreated) RoundCorners(menu.Handle);
        foreach (ToolStripItem item in menu.Items)
        {
            item.ForeColor = Text;
            item.Padding = new Padding(4, 3, 4, 3);
            if (item is ToolStripMenuItem { HasDropDownItems: true } sub) StyleMenu(sub.DropDown);
        }
    }

    private sealed class MenuRenderer : ToolStripProfessionalRenderer
    {
        public MenuRenderer() : base(new MenuColors()) { RoundedEdges = true; }

        protected override void OnRenderMenuItemBackground(ToolStripItemRenderEventArgs e)
        {
            if (!e.Item.Selected || !e.Item.Enabled) return;
            var g = e.Graphics;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            var r = new RectangleF(4, 1, e.Item.Width - 8, e.Item.Height - 2);
            using var path = RoundRect(r, 6);
            using var b = new SolidBrush(Tonal);
            g.FillPath(b, path);
        }

        protected override void OnRenderItemText(ToolStripItemTextRenderEventArgs e)
        {
            e.TextColor = e.Item.Enabled ? Text : SubText;
            base.OnRenderItemText(e);
        }

        protected override void OnRenderArrow(ToolStripArrowRenderEventArgs e)
        {
            e.ArrowColor = SubText;
            base.OnRenderArrow(e);
        }

        protected override void OnRenderItemCheck(ToolStripItemImageRenderEventArgs e)
        {
            // A filled accent circle with a check, instead of the old boxed tick.
            var g = e.Graphics;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            var r = e.ImageRectangle;
            float s = Math.Min(r.Width, r.Height) - 2;
            var c = new RectangleF(r.X + (r.Width - s) / 2, r.Y + (r.Height - s) / 2, s, s);
            using (var b = new SolidBrush(Accent)) g.FillEllipse(b, c);
            using var pen = new Pen(OnAccent, Math.Max(1.6f, s / 9)) { StartCap = LineCap.Round, EndCap = LineCap.Round };
            g.DrawLines(pen, new[]
            {
                new PointF(c.X + s * 0.28f, c.Y + s * 0.52f),
                new PointF(c.X + s * 0.44f, c.Y + s * 0.68f),
                new PointF(c.X + s * 0.73f, c.Y + s * 0.36f),
            });
        }

        protected override void OnRenderSeparator(ToolStripSeparatorRenderEventArgs e)
        {
            int y = e.Item.Height / 2;
            using var pen = new Pen(Divider);
            e.Graphics.DrawLine(pen, 12, y, e.Item.Width - 12, y);
        }

        protected override void OnRenderToolStripBorder(ToolStripRenderEventArgs e)
        {
            // No square border: the window's rounded corners and shadow frame the menu.
        }
    }

    private sealed class MenuColors : ProfessionalColorTable
    {
        public override Color ToolStripDropDownBackground => Surface;
        public override Color ImageMarginGradientBegin => Surface;
        public override Color ImageMarginGradientMiddle => Surface;
        public override Color ImageMarginGradientEnd => Surface;
        public override Color MenuBorder => Surface;
        public override Color MenuItemBorder => Color.Transparent;
        public override Color MenuItemSelected => Tonal;
        public override Color SeparatorDark => Divider;
        public override Color SeparatorLight => Divider;
    }
}

/// <summary>A rounded "pill" button (tonal, or filled accent when <see cref="Primary"/>).</summary>
internal sealed class RoundButton : Button
{
    private bool _hover, _down;
    public bool Primary { get; set; }

    public RoundButton()
    {
        FlatStyle = FlatStyle.Flat;
        FlatAppearance.BorderSize = 0;
        UseVisualStyleBackColor = false;
        Cursor = Cursors.Hand;
        Padding = new Padding(10, 3, 10, 3);
        MinimumSize = new Size(0, 32);
        SetStyle(ControlStyles.SupportsTransparentBackColor | ControlStyles.OptimizedDoubleBuffer, true);
    }

    protected override void OnMouseEnter(EventArgs e) { _hover = true; Invalidate(); base.OnMouseEnter(e); }
    protected override void OnMouseLeave(EventArgs e) { _hover = _down = false; Invalidate(); base.OnMouseLeave(e); }
    protected override void OnMouseDown(MouseEventArgs e) { _down = true; Invalidate(); base.OnMouseDown(e); }
    protected override void OnMouseUp(MouseEventArgs e) { _down = false; Invalidate(); base.OnMouseUp(e); }

    protected override void OnPaint(PaintEventArgs e)
    {
        var g = e.Graphics;
        g.Clear(Parent?.BackColor is { A: 255 } pc ? pc : Theme.Bg);
        g.SmoothingMode = SmoothingMode.AntiAlias;
        Color fill = Primary
            ? (_down ? ControlPaint.Dark(Theme.Accent, 0.1f) : _hover ? ControlPaint.Light(Theme.Accent, 0.15f) : Theme.Accent)
            : (_down ? Theme.TonalPressed : _hover ? Theme.TonalHover : Theme.Tonal);
        var r = new RectangleF(0.5f, 0.5f, Width - 1.5f, Height - 1.5f);
        using (var path = Theme.RoundRect(r, Height / 2f))
        using (var b = new SolidBrush(Enabled ? fill : Theme.Divider))
            g.FillPath(b, path);
        if (Focused && ShowFocusCues)
        {
            using var path = Theme.RoundRect(new RectangleF(1.5f, 1.5f, Width - 3.5f, Height - 3.5f), Height / 2f - 1);
            using var pen = new Pen(Theme.Accent, 1.5f);
            g.DrawPath(pen, path);
        }
        TextRenderer.DrawText(g, Text, Font, ClientRectangle,
            Enabled ? (Primary ? Theme.OnAccent : Theme.OnTonal) : Theme.SubText,
            TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine);
    }
}
