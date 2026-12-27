using System.Text;
using System.Text.Json;
using Zoflib.Cloud;
using Xunit;

/// <summary>spec/thumbnails.md: names from the shared fixtures, reserved keys, sizes, staleness and the COM segment.</summary>
public class ThumbnailTests
{
    [Fact]
    public void NamesEligibilityAndHiddenMatchTheSharedFixtures()
    {
        using var doc = JsonDocument.Parse(File.ReadAllText(Path.Combine(Repo.Root(), "fixtures", "thumbnails", "names.json")));
        var n = 0;
        foreach (var c in doc.RootElement.GetProperty("cases").EnumerateArray())
        {
            // The key comes from its UTF-8 bytes, so nothing on the way can normalize it.
            var key = Encoding.UTF8.GetString(Convert.FromHexString(c.GetProperty("key_utf8_hex").GetString()!));
            Assert.Equal(c.GetProperty("key").GetString(), key);
            var size = c.GetProperty("size").GetInt64();
            var note = c.GetProperty("note").GetString();
            Assert.True(c.GetProperty("name").GetString() == Thumbnails.Name(key, size), note);
            Assert.True(c.GetProperty("eligible").GetBoolean() == Thumbnails.Eligible(key, size), note);
            Assert.True(c.GetProperty("hidden").GetBoolean() == Thumbnails.IsReserved(key), note);
            n++;
        }
        Assert.True(n >= 24);
    }

    [Fact]
    public void ConstantsMatchTheSpec()
    {
        using var doc = JsonDocument.Parse(File.ReadAllText(Path.Combine(Repo.Root(), "spec", "thumbnails.json")));
        var r = doc.RootElement;
        Assert.Equal(Thumbnails.Folder, r.GetProperty("folder").GetString());
        Assert.Equal(Thumbnails.ReservedPrefix, r.GetProperty("reserved_first_segment_prefix").GetString());
        var img = r.GetProperty("image");
        Assert.Equal(Thumbnails.ContentType, img.GetProperty("format").GetString());
        Assert.Equal(Thumbnails.LongSidePx, img.GetProperty("long_side_px").GetInt32());
        Assert.Equal(Thumbnails.QualityStart, img.GetProperty("quality_start").GetInt32());
        Assert.Equal(Thumbnails.TargetMaxBytes, img.GetProperty("target_max_bytes").GetInt32());
        Assert.Equal(Thumbnails.WriterMaxBytes, img.GetProperty("writer_max_bytes").GetInt32());
        Assert.Equal(Thumbnails.ReaderMaxBytes, img.GetProperty("reader_max_bytes").GetInt32());
        Assert.Equal(ThumbMeta.MaxBodyBytes, r.GetProperty("metadata").GetProperty("max_body_bytes").GetInt32());
        Assert.Equal(Thumbnails.FirstViewMaxSourceBytes, r.GetProperty("first_view_max_source_bytes").GetInt64());
        Assert.Equal(Thumbnails.StaleAfter.TotalSeconds, r.GetProperty("stale_after_seconds").GetInt32());
        Assert.Equal(Thumbnails.MissingRetry.TotalSeconds, r.GetProperty("missing_retry_seconds").GetInt32());
        Assert.Equal(Thumbnails.LocalCacheDefaultBytes, r.GetProperty("local_cache_default_bytes").GetInt64());
    }

    [Fact]
    public void NameForSkipsFoldersEmptyAndReservedItems()
    {
        Assert.Equal(Thumbnails.Name("p/a.jpg", 3), Thumbnails.NameFor(new CloudItem("b", "p/a.jpg", "a.jpg", CloudItemKind.File, 3)));
        Assert.Null(Thumbnails.NameFor(new CloudItem("b", "p/", "p", CloudItemKind.Folder)));
        Assert.Null(Thumbnails.NameFor(new CloudItem("b", "p/e.jpg", "e.jpg", CloudItemKind.File, 0)));
        Assert.Null(Thumbnails.NameFor(new CloudItem("b", "p/u.jpg", "u.jpg", CloudItemKind.File)));
        Assert.Null(Thumbnails.NameFor(new CloudItem("b", ".zofle-inbox/x.jpg", "x.jpg", CloudItemKind.File, 9)));
        Assert.Throws<ArgumentOutOfRangeException>(() => Thumbnails.Name("a", -1));
    }

    [Fact]
    public void ScaledSizeKeepsAspectAndNeverUpscales()
    {
        Assert.Equal((400, 300), Thumbnails.ScaledSize(4032, 3024));
        Assert.Equal((300, 400), Thumbnails.ScaledSize(3024, 4032));
        Assert.Equal((400, 400), Thumbnails.ScaledSize(1000, 1000));
        Assert.Equal((400, 1), Thumbnails.ScaledSize(10000, 1));
        Assert.Equal((120, 80), Thumbnails.ScaledSize(120, 80));
        Assert.Equal((320, 180), Thumbnails.ScaledSize(1920, 1080, Thumbnails.SmallLongSidePx));
        Assert.Throws<ArgumentOutOfRangeException>(() => Thumbnails.ScaledSize(0, 10));
    }

    [Fact]
    public void StaleOnlyWhenTheFileIsMoreThanAnHourNewer()
    {
        var t = new DateTimeOffset(2026, 12, 27, 10, 0, 0, TimeSpan.Zero);
        Assert.False(Thumbnails.IsStale(t, t.AddHours(1)));
        Assert.True(Thumbnails.IsStale(t, t.AddHours(1).AddSeconds(1)));
        Assert.False(Thumbnails.IsStale(t, t.AddDays(-3)));
    }

    [Fact]
    public void VisibleDropsAppData()
    {
        CloudItem F(string p) => new("b", p, p, CloudItemKind.File, 1);
        var shown = Thumbnails.Visible([F("a.jpg"), F(".zofle-thumbs/v1/00/x.jpg"), F(".zofle-inbox/y"), F("q/.zofle-thumbs/z.jpg"), F(".zofle")]);
        Assert.Equal(["a.jpg", "q/.zofle-thumbs/z.jpg", ".zofle"], shown.Select(x => x.Path));
    }

    static readonly byte[] Jfif = [0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, (byte)'J', (byte)'F', (byte)'I', (byte)'F', 0, 1, 1, 0, 0, 1, 0, 1, 0, 0,
        0xFF, 0xDB, 0x00, 0x04, 0x11, 0x22, 0xFF, 0xDA, 0x00, 0x02, 0x55, 0x66, 0xFF, 0xD9];

    [Fact]
    public void MetaRoundTripsAfterApp0AndReplacesTheOldSegment()
    {
        var meta = new ThumbMeta(ThumbKind.Video, 3481234, 1920, 1080, durationMs: 61500, taken: "2026-07-14T18:02:11+02:00");
        Assert.Equal("{\"v\":1,\"kind\":\"video\",\"size\":3481234,\"w\":1920,\"h\":1080,\"duration_ms\":61500,\"taken\":\"2026-07-14T18:02:11+02:00\"}", meta.ToJson());
        var once = ThumbJpeg.WithMeta(Jfif, meta);
        Assert.Equal(Jfif[..20], once[..20]);
        Assert.Equal(new byte[] { 0xFF, 0xFE }, once[20..22]);
        Assert.Equal(meta, ThumbJpeg.ReadMeta(once));
        var twice = ThumbJpeg.WithMeta(once, new ThumbMeta(ThumbKind.Image, 5));
        Assert.Equal(ThumbKind.Image, ThumbJpeg.ReadMeta(twice)!.Kind);
        Assert.Equal(Jfif.Length + 4 + 12 + Encoding.UTF8.GetByteCount(new ThumbMeta(ThumbKind.Image, 5).ToJson()), twice.Length);
        Assert.Equal(Jfif[20..], twice[^(Jfif.Length - 20)..]);
    }

    [Fact]
    public void MetaGoesAfterSoiWithoutApp0AndBadInputIsTolerated()
    {
        byte[] bare = [0xFF, 0xD8, 0xFF, 0xDB, 0x00, 0x03, 0x01, 0xFF, 0xDA, 0x00, 0x02, 0xFF, 0xD9];
        var with = ThumbJpeg.WithMeta(bare, new ThumbMeta(ThumbKind.Pdf, 10, pages: 3));
        Assert.Equal(new byte[] { 0xFF, 0xD8, 0xFF, 0xFE }, with[..4]);
        Assert.Equal(3, ThumbJpeg.ReadMeta(with)!.Pages);
        Assert.Null(ThumbJpeg.ReadMeta(bare));
        Assert.Null(ThumbJpeg.ReadMeta([1, 2, 3]));
        Assert.Throws<ArgumentException>(() => ThumbJpeg.WithMeta([1, 2, 3, 4], new ThumbMeta(ThumbKind.Image, 1)));
        Assert.Null(ThumbMeta.Parse("{\"kind\":\"image\"}"));
        Assert.Null(ThumbMeta.Parse("not json"));
        var odd = ThumbMeta.Parse("{\"v\":2,\"kind\":\"hologram\",\"size\":7,\"taken\":\"yesterday\",\"extra\":true}")!;
        Assert.Equal((2, ThumbKind.Other, 7L, (string?)null), (odd.Version, odd.Kind, odd.Size, odd.Taken));
        Assert.Throws<ArgumentException>(() => new ThumbMeta(ThumbKind.Image, 1, taken: "2026-07-14"));
    }
}

static class Repo
{
    public static string Root()
    {
        var d = new DirectoryInfo(AppContext.BaseDirectory);
        while (d is not null && !File.Exists(Path.Combine(d.FullName, "spec", "contract.json"))) d = d.Parent;
        return d?.FullName ?? throw new InvalidOperationException("repo root not found");
    }
}
