using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Zoflib.Cloud;

/// <summary>
/// Thumbnails kept beside the files (spec/thumbnails.md, version 1): their names, which keys are reserved, the picture
/// size, the staleness rule and the facts carried inside the JPEG. Making and decoding the picture is the app's job.
/// </summary>
public static class Thumbnails
{
    public const int Version = 1;
    public const string Folder = ".zofle-thumbs/";
    public const string ReservedPrefix = ".zofle-";
    public const string ContentType = "image/jpeg";
    public const int LongSidePx = 400;
    public const int SmallLongSidePx = 320;
    public const int QualityStart = 80;
    public static readonly IReadOnlyList<int> QualitySteps = [80, 70, 60, 50];
    public const int TargetMaxBytes = 40 * 1024;
    public const int WriterMaxBytes = 96 * 1024;
    public const int ReaderMaxBytes = 256 * 1024;
    public const long FirstViewMaxSourceBytes = 20L * 1024 * 1024;
    public static readonly TimeSpan StaleAfter = TimeSpan.FromHours(1);
    public static readonly TimeSpan MissingRetry = TimeSpan.FromHours(24);
    public const long LocalCacheDefaultBytes = 200L * 1024 * 1024;

    static readonly byte[] Tag = "zofle-thumb-v1\n"u8.ToArray();
    static readonly byte[] Reserved = Encoding.ASCII.GetBytes(ReservedPrefix);

    /// <summary>The thumbnail's key for the file <paramref name="key"/> (exactly as listed, byte for byte, no
    /// normalization) of <paramref name="size"/> bytes.</summary>
    public static string Name(string key, long size)
    {
        ArgumentNullException.ThrowIfNull(key);
        ArgumentOutOfRangeException.ThrowIfNegative(size);
        var keyBytes = Encoding.UTF8.GetBytes(key);
        var sizeBytes = Encoding.ASCII.GetBytes(size.ToString(CultureInfo.InvariantCulture));
        var input = new byte[Tag.Length + keyBytes.Length + 1 + sizeBytes.Length];
        Tag.CopyTo(input, 0);
        keyBytes.CopyTo(input, Tag.Length);
        input[Tag.Length + keyBytes.Length] = 0x0A;
        sizeBytes.CopyTo(input, Tag.Length + keyBytes.Length + 1);
        var hex = Convert.ToHexStringLower(SHA256.HashData(input));
        return $"{Folder}v{Version}/{hex[..2]}/{hex}.jpg";
    }

    /// <summary>App data (first path segment starts with <c>.zofle-</c>): never listed, searched, counted or
    /// thumbnailed. Checked on the UTF-8 bytes of the key itself.</summary>
    public static bool IsReserved(string key)
    {
        ArgumentNullException.ThrowIfNull(key);
        ReadOnlySpan<byte> bytes = Encoding.UTF8.GetBytes(key);
        var slash = bytes.IndexOf((byte)'/');
        var first = slash < 0 ? bytes : bytes[..slash];
        return first.StartsWith(Reserved);
    }

    /// <summary>Whether the file may have a thumbnail: not a folder entry, not reserved, not empty.</summary>
    public static bool Eligible(string key, long size) =>
        size > 0 && !string.IsNullOrEmpty(key) && !key.EndsWith('/') && !IsReserved(key);

    /// <summary><paramref name="items"/> without reserved keys: for lists, search results and counts the app builds
    /// itself (the stores already leave them out of list and search).</summary>
    public static IReadOnlyList<CloudItem> Visible(IEnumerable<CloudItem> items) => items.Where(i => !IsReserved(i.Path)).ToArray();

    /// <summary>The thumbnail of <paramref name="item"/>, or null when it can have none.</summary>
    public static string? NameFor(CloudItem item) =>
        item.Kind == CloudItemKind.File && item.Size is long size && Eligible(item.Path, size) ? Name(item.Path, size) : null;

    /// <summary>Pixel size for a <paramref name="width"/> x <paramref name="height"/> source (after orientation):
    /// long side <paramref name="longSide"/>, never upscaled.</summary>
    public static (int Width, int Height) ScaledSize(int width, int height, int longSide = LongSidePx)
    {
        if (width <= 0 || height <= 0) throw new ArgumentOutOfRangeException(nameof(width), "size must be positive");
        if (Math.Max(width, height) <= longSide) return (width, height);
        var scale = (double)longSide / Math.Max(width, height);
        var w = width >= height ? longSide : Math.Max(1, (int)Math.Round(width * scale, MidpointRounding.AwayFromZero));
        var h = height > width ? longSide : Math.Max(1, (int)Math.Round(height * scale, MidpointRounding.AwayFromZero));
        return (w, h);
    }

    /// <summary>Whether a thumbnail last written at <paramref name="thumbModified"/> may be made again for a file
    /// modified at <paramref name="fileModified"/> (more than an hour newer).</summary>
    public static bool IsStale(DateTimeOffset thumbModified, DateTimeOffset fileModified) => fileModified - thumbModified > StaleAfter;
}

public enum ThumbKind { Image, Video, Audio, Pdf, Other }

/// <summary>Facts about the source file carried in the thumbnail's COM segment (spec/thumbnails.md section 3).</summary>
public sealed record ThumbMeta
{
    public const int MaxBodyBytes = 1024;
    static readonly Regex TakenPattern = new(@"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(Z|[+-]\d{2}:\d{2})?$", RegexOptions.CultureInvariant);

    public ThumbMeta(ThumbKind kind, long size, int? width = null, int? height = null, long? durationMs = null,
        string? taken = null, int? pages = null, int version = Thumbnails.Version)
    {
        ArgumentOutOfRangeException.ThrowIfNegative(size);
        if (taken is not null && !TakenPattern.IsMatch(taken))
            throw new ArgumentException("taken must be YYYY-MM-DDTHH:MM:SS with an optional Z or +HH:MM", nameof(taken));
        (Kind, Size, Width, Height, DurationMs, Taken, Pages, Version) = (kind, size, width, height, durationMs, taken, pages, version);
    }

    public ThumbKind Kind { get; }
    public long Size { get; }
    public int? Width { get; }
    public int? Height { get; }
    public long? DurationMs { get; }
    public string? Taken { get; }
    public int? Pages { get; }
    public int Version { get; }

    /// <summary>The JSON body: fields in a fixed order, no spaces.</summary>
    public string ToJson()
    {
        var b = new StringBuilder();
        b.Append("{\"v\":").Append(Version.ToString(CultureInfo.InvariantCulture));
        b.Append(",\"kind\":\"").Append(Wire(Kind)).Append('"');
        b.Append(",\"size\":").Append(Size.ToString(CultureInfo.InvariantCulture));
        if (Width is int w) b.Append(",\"w\":").Append(w.ToString(CultureInfo.InvariantCulture));
        if (Height is int h) b.Append(",\"h\":").Append(h.ToString(CultureInfo.InvariantCulture));
        if (DurationMs is long d) b.Append(",\"duration_ms\":").Append(d.ToString(CultureInfo.InvariantCulture));
        if (Taken is not null) b.Append(",\"taken\":\"").Append(Taken).Append('"');
        if (Pages is int p) b.Append(",\"pages\":").Append(p.ToString(CultureInfo.InvariantCulture));
        return b.Append('}').ToString();
    }

    /// <summary>Reads a body; null when it is not a JSON object with <c>v</c>, <c>kind</c> and <c>size</c>. Unknown
    /// fields are ignored; a <c>taken</c> in another shape is dropped.</summary>
    public static ThumbMeta? Parse(string json)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            var o = doc.RootElement;
            if (o.ValueKind != JsonValueKind.Object) return null;
            long? Num(string k) => o.TryGetProperty(k, out var v) && v.ValueKind == JsonValueKind.Number ? v.GetInt64() : null;
            var taken = o.TryGetProperty("taken", out var t) && t.ValueKind == JsonValueKind.String && TakenPattern.IsMatch(t.GetString()!) ? t.GetString() : null;
            return new ThumbMeta(KindOf(o.GetProperty("kind").GetString() ?? ""), o.GetProperty("size").GetInt64(),
                (int?)Num("w"), (int?)Num("h"), Num("duration_ms"), taken, (int?)Num("pages"), o.GetProperty("v").GetInt32());
        }
        catch (Exception e) when (e is JsonException or KeyNotFoundException or InvalidOperationException or FormatException or ArgumentException or OverflowException)
        {
            return null;
        }
    }

    static string Wire(ThumbKind k) => k.ToString().ToLowerInvariant();
    static ThumbKind KindOf(string wire) => wire switch
    {
        "image" => ThumbKind.Image, "video" => ThumbKind.Video, "audio" => ThumbKind.Audio, "pdf" => ThumbKind.Pdf, _ => ThumbKind.Other,
    };
}

/// <summary>Puts <see cref="ThumbMeta"/> into a JPEG and reads it back, as a COM segment before the first SOS.</summary>
public static class ThumbJpeg
{
    const byte SOI = 0xD8, APP0 = 0xE0, COM = 0xFE, SOS = 0xDA, EOI = 0xD9;
    static readonly byte[] Prefix = "zofle-thumb\0"u8.ToArray();

    readonly record struct Segment(byte Marker, int Start, int End);

    /// <summary><paramref name="jpeg"/> with the metadata segment after APP0 (JFIF) when there is one, else after
    /// SOI. An older segment of ours is dropped; other segments and the image data are kept byte for byte.</summary>
    public static byte[] WithMeta(byte[] jpeg, ThumbMeta meta)
    {
        var body = Encoding.UTF8.GetBytes(meta.ToJson());
        if (body.Length > ThumbMeta.MaxBodyBytes) throw new ArgumentException($"metadata over {ThumbMeta.MaxBodyBytes} bytes", nameof(meta));
        var segments = Segments(jpeg) ?? throw new ArgumentException("not a JPEG", nameof(jpeg));
        var payload = Prefix.Concat(body).ToArray();
        using var o = new MemoryStream(jpeg.Length + payload.Length + 4);
        o.Write(jpeg, 0, 2);
        var at = 2;
        var written = false;
        foreach (var s in segments)
        {
            if (!written && s.Marker != APP0) { WriteCom(o, payload); written = true; }
            at = s.End;
            if (s.Marker == COM && IsOurs(jpeg, s)) continue;
            o.Write(jpeg, s.Start, s.End - s.Start);
        }
        if (!written) WriteCom(o, payload);
        o.Write(jpeg, at, jpeg.Length - at);
        return o.ToArray();
    }

    /// <summary>The metadata in <paramref name="jpeg"/>, or null when there is none or it does not parse (the
    /// picture still shows; the facts are then unknown).</summary>
    public static ThumbMeta? ReadMeta(byte[] jpeg)
    {
        foreach (var s in Segments(jpeg) ?? [])
            if (s.Marker == COM && IsOurs(jpeg, s))
            {
                var from = s.Start + 4 + Prefix.Length;
                return ThumbMeta.Parse(Encoding.UTF8.GetString(jpeg, from, s.End - from));
            }
        return null;
    }

    static void WriteCom(Stream o, byte[] payload)
    {
        var len = payload.Length + 2;
        o.Write([0xFF, COM, (byte)(len >> 8), (byte)len]);
        o.Write(payload);
    }

    static bool IsOurs(byte[] jpeg, Segment s) =>
        s.End - s.Start >= 4 + Prefix.Length && jpeg.AsSpan(s.Start + 4, Prefix.Length).SequenceEqual(Prefix);

    /// <summary>The marker segments between SOI and the first SOS (or EOI); null when this is not a JPEG.</summary>
    static List<Segment>? Segments(byte[] jpeg)
    {
        if (jpeg.Length < 4 || jpeg[0] != 0xFF || jpeg[1] != SOI) return null;
        var list = new List<Segment>();
        var i = 2;
        while (i + 1 < jpeg.Length)
        {
            if (jpeg[i] != 0xFF) return null;
            var marker = jpeg[i + 1];
            if (marker == 0xFF) { i++; continue; }
            if (marker == SOS || marker == EOI) return list;
            if (marker is >= 0xD0 and <= 0xD7 or 0x01) { i += 2; continue; }
            if (i + 3 >= jpeg.Length) return null;
            var len = (jpeg[i + 2] << 8) | jpeg[i + 3];
            if (len < 2 || i + 2 + len > jpeg.Length) return null;
            list.Add(new Segment(marker, i, i + 2 + len));
            i += 2 + len;
        }
        return null;
    }
}
