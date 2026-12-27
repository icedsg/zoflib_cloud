namespace Zoflib.Cloud;

/// <summary>Shared rules for file downloads and byte ranges.</summary>
static class FileDownload
{
    public const int DefaultLinkSeconds = 900, MinLinkSeconds = 1, MaxLinkSeconds = 7 * 24 * 3600;

    /// <summary>Writes through <paramref name="copy"/> into a <c>.zoflib-*.part</c> file beside <paramref name="file"/>,
    /// then moves it over the target. The part file is removed on any failure or cancellation.</summary>
    public static async Task<CloudItem> WriteAsync(string file, Func<Stream, Task> copy, CloudItem item, CancellationToken ct)
    {
        ArgumentException.ThrowIfNullOrEmpty(file);
        var full = Path.GetFullPath(file);
        var dir = Path.GetDirectoryName(full) ?? throw new CloudException(CloudErrorCode.InvalidConfig, "The target file needs a folder.");
        Directory.CreateDirectory(dir);
        var part = Path.Combine(dir, $".zoflib-{Guid.NewGuid():N}.part");
        try
        {
            await using (var s = new FileStream(part, FileMode.CreateNew, FileAccess.Write, FileShare.None, 81920, FileOptions.Asynchronous))
            {
                await copy(s).ConfigureAwait(false);
                await s.FlushAsync(ct).ConfigureAwait(false);
            }
            if (ct.IsCancellationRequested) throw new CloudException(CloudErrorCode.Cancelled, "Operation cancelled.");
            File.Move(part, full, overwrite: true);
            return item with { Size = new FileInfo(full).Length };
        }
        catch (OperationCanceledException e) { throw new CloudException(CloudErrorCode.Cancelled, "Operation cancelled.", inner: e); }
        finally { try { File.Delete(part); } catch (IOException) { } catch (UnauthorizedAccessException) { } }
    }

    public static void CheckRange(long offset, int length)
    {
        if (offset < 0 || length < 0) throw new CloudException(CloudErrorCode.InvalidConfig, "Offset and length must not be negative.");
    }

    /// <summary>How many bytes of <paramref name="item"/> a read of <paramref name="length"/> at
    /// <paramref name="offset"/> returns.</summary>
    public static int Clamp(CloudItem item, long offset, int length)
    {
        if (item.Kind != CloudItemKind.File) throw new CloudException(CloudErrorCode.NotFound, "No such file.");
        var size = item.Size ?? 0;
        return offset >= size ? 0 : (int)Math.Min(length, size - offset);
    }

    public static int LinkSeconds(TimeSpan? expiresIn)
    {
        var s = expiresIn is { } t ? t.TotalSeconds : DefaultLinkSeconds;
        if (s < MinLinkSeconds || s > MaxLinkSeconds)
            throw new CloudException(CloudErrorCode.InvalidConfig, "A signed link lasts from 1 second to 7 days.");
        return (int)Math.Ceiling(s);
    }
}
