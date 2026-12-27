using System.Diagnostics;
using System.Net;
using System.Net.Http.Headers;
using System.Text;
using Zoflib.Cloud;
using Xunit;

/// <summary>File download, byte ranges, signed links and hidden app data, on the memory store and on
/// conformance/fake_s3.py (which checks every signature, header-signed and query-signed).</summary>
public sealed class TransferTests : IDisposable
{
    readonly string dir = Path.Combine(Path.GetTempPath(), "zoflib-test-" + Guid.NewGuid().ToString("N"));
    public TransferTests() => Directory.CreateDirectory(dir);
    public void Dispose() { try { Directory.Delete(dir, true); } catch (IOException) { } }

    static MemoryCloudStore Memory(params (string, byte[])[] seed) { var s = new MemoryCloudStore("b"); s.Reset(seed); return s; }

    [Fact]
    public async Task DownloadToFileReplacesAndLeavesNoPartFile()
    {
        var s = Memory(("a/v.bin", Enumerable.Repeat((byte)7, 5000).ToArray()));
        var file = Path.Combine(dir, "deep", "er", "v.bin");
        var item = await s.DownloadToFileAsync("b", "a/v.bin", file);
        Assert.Equal(5000, item.Size);
        Assert.Equal(Enumerable.Repeat((byte)7, 5000), File.ReadAllBytes(file));
        File.WriteAllText(file, "old");
        await s.DownloadToFileAsync("b", "a/v.bin", file);
        Assert.Equal(5000, new FileInfo(file).Length);
        Assert.Equal(["v.bin"], Directory.GetFiles(Path.GetDirectoryName(file)!).Select(Path.GetFileName));
        var quota = await Assert.ThrowsAsync<CloudException>(() => s.DownloadToFileAsync("b", "a/v.bin", Path.Combine(dir, "x"), new(MaxBytes: 10)));
        Assert.Equal(CloudErrorCode.Quota, quota.Code);
        var missing = await Assert.ThrowsAsync<CloudException>(() => s.DownloadToFileAsync("b", "nope", Path.Combine(dir, "y")));
        Assert.Equal(CloudErrorCode.NotFound, missing.Code);
        Assert.False(File.Exists(Path.Combine(dir, "x")));
        Assert.False(File.Exists(Path.Combine(dir, "y")));
        Assert.Empty(Directory.GetFiles(dir, "*.part", SearchOption.AllDirectories));
    }

    [Fact]
    public async Task CancelledDownloadKeepsTheOldFile()
    {
        var s = Memory(("v.bin", new byte[100]));
        var file = Path.Combine(dir, "v.bin");
        File.WriteAllText(file, "old");
        using var c = new CancellationTokenSource(); c.Cancel();
        await Assert.ThrowsAnyAsync<Exception>(() => s.DownloadToFileAsync("b", "v.bin", file, ct: c.Token));
        Assert.Equal("old", File.ReadAllText(file));
        Assert.Equal(["v.bin"], Directory.GetFiles(dir).Select(Path.GetFileName));
    }

    [Fact]
    public async Task ReadRangeClampsToTheFile()
    {
        var s = Memory(("t.txt", "0123456789"u8.ToArray()));
        Assert.Equal("234", Encoding.ASCII.GetString(await s.ReadAsync("b", "t.txt", 2, 3)));
        Assert.Equal("89", Encoding.ASCII.GetString(await s.ReadAsync("b", "t.txt", 8, 100)));
        Assert.Empty(await s.ReadAsync("b", "t.txt", 10, 5));
        Assert.Empty(await s.ReadAsync("b", "t.txt", 3, 0));
        Assert.Equal(CloudErrorCode.InvalidConfig, (await Assert.ThrowsAsync<CloudException>(() => s.ReadAsync("b", "t.txt", -1, 2))).Code);
        Assert.Equal(CloudErrorCode.NotFound, (await Assert.ThrowsAsync<CloudException>(() => s.ReadAsync("b", "nope", 0, 2))).Code);
    }

    [Fact]
    public async Task InterfaceDefaultsWorkForOtherStores()
    {
        ICloudStore s = new StreamOnly(Memory(("t.txt", "0123456789"u8.ToArray())));
        Assert.Equal("456", Encoding.ASCII.GetString(await s.ReadAsync("b", "t.txt", 4, 3)));
        var file = Path.Combine(dir, "t.txt");
        Assert.Equal(10, (await s.DownloadToFileAsync("b", "t.txt", file)).Size);
        Assert.Equal("0123456789", File.ReadAllText(file));
        Assert.Equal(CloudErrorCode.Unsupported, (await Assert.ThrowsAsync<CloudException>(() => s.SignedLinkAsync("b", "t.txt"))).Code);
    }

    [Fact]
    public async Task MemoryStoreHasNoSignedLinks()
    {
        var e = await Assert.ThrowsAsync<CloudException>(() => Memory(("v.mp4", [1])).SignedLinkAsync("b", "v.mp4"));
        Assert.Equal(CloudErrorCode.Unsupported, e.Code);
    }

    [Fact]
    public async Task AppDataHiddenFromListsAndSearch()
    {
        var thumb = Thumbnails.Name("p/a.jpg", 3);
        var s = Memory(("p/a.jpg", [1, 2, 3]), (thumb, [9]), (".zofle-inbox/x.jpg", [1]), (".zofle-thumbsfoo.jpg", [1]), ("q/.zofle-thumbs/ok.jpg", [1]), (".zoflex.jpg", [1]));
        Assert.Equal([".zoflex.jpg", "p/", "q/"], (await s.ListAsync("b")).Items.Select(x => x.Path));
        Assert.Equal([".zoflex.jpg", "p/a.jpg", "q/.zofle-thumbs/ok.jpg"], (await s.SearchAsync("b", "", ".jpg")).Items.Select(x => x.Path).Order(StringComparer.Ordinal));
        // Browsing inside app data on purpose still works, and a thumbnail is reachable by its name.
        Assert.Single((await s.SearchAsync("b", ".zofle-thumbs/", ".jpg")).Items);
        Assert.Equal(["v1/"], (await s.ListAsync("b", ".zofle-thumbs/")).Items.Select(x => x.Name + "/"));
        Assert.Equal(1, (await s.StatAsync("b", thumb)).Size);
        Assert.Equal([9], await s.ReadAsync("b", thumb, 0, 10));
    }

    [Fact]
    public async Task S3RangeFileDownloadSignedLinkAndHiddenKeys()
    {
        using var fake = FakeS3.Start();
        if (fake is null) return; // no Python on this machine: the memory tests above still run
        var bucket = "zoflib-" + Guid.NewGuid().ToString("N")[..8];
        var cfg = new S3ConnectionConfig("minio", fake.Endpoint, "us-east-1", "test", Root: bucket, AllowInsecureHttp: true);
        using var s = new S3CloudStore(cfg, (r, t, c) => ValueTask.FromResult(new CloudCredential(FakeS3.Access, FakeS3.Secret)));
        var video = new byte[300_000];
        new Random(7).NextBytes(video);
        // Seeded with plain signed PUTs (no chunked payload), which is what the fake accepts.
        using (var admin = new Amazon.S3.AmazonS3Client(new Amazon.Runtime.BasicAWSCredentials(FakeS3.Access, FakeS3.Secret), new Amazon.S3.AmazonS3Config { ServiceURL = fake.Endpoint.ToString().TrimEnd('/'), ForcePathStyle = true, AuthenticationRegion = "us-east-1" }))
            foreach (var (k, b) in new[] { ("clips/v.mp4", video), (Thumbnails.Name("clips/v.mp4", video.Length), new byte[] { 0xFF, 0xD8, 0xFF, 0xD9 }), (".zofle-inbox/pack.zip", new byte[] { 1 }) })
                await admin.PutObjectAsync(new Amazon.S3.Model.PutObjectRequest { BucketName = bucket, Key = k, InputStream = new MemoryStream(b), UseChunkEncoding = false });

        // Hidden keys: the top lists only the person's folder, search finds only the file.
        Assert.Equal(["clips/"], (await s.ListAsync(bucket)).Items.Select(x => x.Path));
        Assert.Equal(["clips/v.mp4"], (await s.SearchAsync(bucket, "", "")).Items.Select(x => x.Path));
        Assert.Single((await s.ListAsync(bucket, ".zofle-thumbs/")).Items);

        // Range read: Range header, clamped, empty past the end.
        Assert.Equal(video[1000..1100], await s.ReadAsync(bucket, "clips/v.mp4", 1000, 100));
        Assert.Equal(video[^10..], await s.ReadAsync(bucket, "clips/v.mp4", video.Length - 10, 4096));
        Assert.Empty(await s.ReadAsync(bucket, "clips/v.mp4", video.Length, 10));

        // File download.
        var file = Path.Combine(dir, "cache", "v.mp4");
        Assert.Equal(video.Length, (await s.DownloadToFileAsync(bucket, "clips/v.mp4", file)).Size);
        Assert.Equal(video, File.ReadAllBytes(file));
        Assert.Empty(Directory.GetFiles(Path.GetDirectoryName(file)!, "*.part"));

        // Signed link: a player reads it by byte ranges with no credentials; the fake checks the query signature.
        var link = await s.SignedLinkAsync(bucket, "clips/v.mp4", TimeSpan.FromMinutes(5));
        // Checked without printing the link, also when an assertion fails.
        Assert.True(link.Query.Contains("X-Amz-Algorithm=AWS4-HMAC-SHA256", StringComparison.Ordinal), "signed link is not SigV4");
        Assert.True(link.Query.Contains("X-Amz-Expires=300", StringComparison.Ordinal), "signed link expiry is not 300 s");
        using var http = new HttpClient();
        using (var req = new HttpRequestMessage(HttpMethod.Get, link)) {
            req.Headers.Range = new RangeHeaderValue(0, 1023);
            using var res = await http.SendAsync(req);
            Assert.Equal(HttpStatusCode.PartialContent, res.StatusCode);
            Assert.Equal(video[..1024], await res.Content.ReadAsByteArrayAsync());
        }
        using (var whole = await http.GetAsync(link)) Assert.Equal(video, await whole.Content.ReadAsByteArrayAsync());
        // A changed link is refused.
        var forged = new Uri(link.GetLeftPart(UriPartial.Path).Replace("clips/v.mp4", "clips/w.mp4") + link.Query);
        using (var bad = await http.GetAsync(forged)) Assert.Equal(HttpStatusCode.Forbidden, bad.StatusCode);

        Assert.Equal(CloudErrorCode.NotFound, (await Assert.ThrowsAsync<CloudException>(() => s.SignedLinkAsync(bucket, "clips/none.mp4"))).Code);
        Assert.Equal(CloudErrorCode.InvalidConfig, (await Assert.ThrowsAsync<CloudException>(() => s.SignedLinkAsync(bucket, "clips/v.mp4", TimeSpan.FromDays(8)))).Code);
        Assert.Equal(CloudErrorCode.InvalidConfig, (await Assert.ThrowsAsync<CloudException>(() => s.SignedLinkAsync(bucket, "clips/v.mp4", TimeSpan.Zero))).Code);
    }

    /// <summary>A store that only implements the original operations, to exercise the interface defaults.</summary>
    sealed class StreamOnly(ICloudStore inner) : ICloudStore
    {
        public Task<CloudCapabilities> TestConnectionAsync(CancellationToken ct = default) => inner.TestConnectionAsync(ct);
        public Task<IReadOnlyList<CloudItem>> ListRootsAsync(CancellationToken ct = default) => inner.ListRootsAsync(ct);
        public Task<CloudPage> ListAsync(string r, string p = "", string? t = null, OperationOptions? o = null, CancellationToken ct = default) => inner.ListAsync(r, p, t, o, ct);
        public Task<CloudItem> StatAsync(string r, string p, CancellationToken ct = default) => inner.StatAsync(r, p, ct);
        public Task<SearchResult> SearchAsync(string r, string u, string q, OperationOptions? o = null, CancellationToken ct = default) => inner.SearchAsync(r, u, q, o, ct);
        public Task DownloadAsync(string r, string p, Stream d, OperationOptions? o = null, CancellationToken ct = default) => inner.DownloadAsync(r, p, d, o, ct);
        public Task<OperationReceipt> UploadAsync(string r, string p, Stream c, OperationOptions? o = null, CancellationToken ct = default) => inner.UploadAsync(r, p, c, o, ct);
        public Task<OperationReceipt> CopyAsync(string r, string p, string to, OperationOptions? o = null, CancellationToken ct = default) => inner.CopyAsync(r, p, to, o, ct);
        public Task<OperationReceipt> MoveAsync(string r, string p, string to, OperationOptions? o = null, CancellationToken ct = default) => inner.MoveAsync(r, p, to, o, ct);
        public Task<OperationReceipt> DeleteAsync(string r, string p, OperationOptions? o = null, CancellationToken ct = default) => inner.DeleteAsync(r, p, o, ct);
    }
}

/// <summary>conformance/fake_s3.py on a free loopback port, stopped on dispose.</summary>
sealed class FakeS3 : IDisposable
{
    public const string Access = "zoflibtest", Secret = "zoflibtestsecret";
    readonly Process process;
    public Uri Endpoint { get; }
    FakeS3(Process p, int port) { process = p; Endpoint = new Uri($"http://127.0.0.1:{port}"); }

    public static FakeS3? Start()
    {
        var script = Path.Combine(Repo.Root(), "conformance", "fake_s3.py");
        foreach (var python in OperatingSystem.IsWindows() ? new[] { "python", "py" } : ["python3", "python"])
        {
            Process? p = null;
            try
            {
                p = Process.Start(new ProcessStartInfo(python) { ArgumentList = { "-I", script, "0" }, RedirectStandardOutput = true, UseShellExecute = false });
                if (p is null) continue;
                var line = p.StandardOutput.ReadLine();
                if (int.TryParse(line, out var port)) return new FakeS3(p, port);
                p.Kill(true); p.Dispose();
            }
            catch (System.ComponentModel.Win32Exception) { p?.Dispose(); }
        }
        return null;
    }

    public void Dispose() { try { process.Kill(true); } catch (InvalidOperationException) { } process.Dispose(); }
}
