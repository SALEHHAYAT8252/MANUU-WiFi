Add-Type -AssemblyName System.Drawing
$bmp = New-Object System.Drawing.Bitmap(64, 64)
$g = [System.Drawing.Graphics]::FromImage($bmp)
$g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias

$rect = New-Object System.Drawing.Rectangle(0, 0, 64, 64)
$bg = New-Object System.Drawing.Drawing2D.LinearGradientBrush($rect, [System.Drawing.Color]::FromArgb(11,31,58), [System.Drawing.Color]::FromArgb(21,62,110), 135)
$g.FillRectangle($bg, $rect)

$pts = [System.Drawing.PointF[]]@(
    (New-Object System.Drawing.PointF(32, 9)),
    (New-Object System.Drawing.PointF(51, 17)),
    (New-Object System.Drawing.PointF(51, 32)),
    (New-Object System.Drawing.PointF(43, 49)),
    (New-Object System.Drawing.PointF(32, 56)),
    (New-Object System.Drawing.PointF(21, 49)),
    (New-Object System.Drawing.PointF(13, 32)),
    (New-Object System.Drawing.PointF(13, 17))
)
$fill = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(22,58,99))
$stroke = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(56,189,248), 2.0)
$g.FillPolygon($fill, $pts)
$g.DrawPolygon($stroke, $pts)

$p1 = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(56,189,248), 3.0)
$p1.StartCap = [System.Drawing.Drawing2D.LineCap]::Round
$p1.EndCap = [System.Drawing.Drawing2D.LineCap]::Round
$g.DrawArc($p1, 19, 21, 26, 18, 220, 100)

$p2 = New-Object System.Drawing.Pen([System.Drawing.Color]::White, 3.0)
$p2.StartCap = [System.Drawing.Drawing2D.LineCap]::Round
$p2.EndCap = [System.Drawing.Drawing2D.LineCap]::Round
$g.DrawArc($p2, 24, 28, 16, 12, 220, 100)

$bolt = [System.Drawing.PointF[]]@(
    (New-Object System.Drawing.PointF(33, 35)),
    (New-Object System.Drawing.PointF(27, 44)),
    (New-Object System.Drawing.PointF(31, 44)),
    (New-Object System.Drawing.PointF(30, 51)),
    (New-Object System.Drawing.PointF(37, 41)),
    (New-Object System.Drawing.PointF(32, 41))
)
$boltBr = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(16,185,129))
$g.FillPolygon($boltBr, $bolt)
$g.Dispose()

# Save PNG inside ICO container (supported by Windows Vista+ and csc /win32icon)
$pngStream = New-Object System.IO.MemoryStream
$bmp.Save($pngStream, [System.Drawing.Imaging.ImageFormat]::Png)
$pngBytes = $pngStream.ToArray()

$fs = [System.IO.File]::OpenWrite('d:\WIFI\windows-app\manuu_wifi.ico')
$bw = New-Object System.IO.BinaryWriter($fs)
$bw.Write([UInt16]0)   # Reserved
$bw.Write([UInt16]1)   # Type: Icon
$bw.Write([UInt16]1)   # Count
$bw.Write([Byte]64)    # Width
$bw.Write([Byte]64)    # Height
$bw.Write([Byte]0)     # ColorCount
$bw.Write([Byte]0)     # Reserved
$bw.Write([UInt16]1)   # Planes
$bw.Write([UInt16]32)  # BitCount
$bw.Write([UInt32]$pngBytes.Length)
$bw.Write([UInt32]22)  # Offset
$bw.Write($pngBytes)
$bw.Close()
$fs.Close()
$bmp.Dispose()
Write-Host "Created manuu_wifi.ico"
