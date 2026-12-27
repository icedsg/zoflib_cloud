namespace Zoflib.Cloud;

public static class Contract { public const string Version = "0.1.0"; }
public enum CloudItemKind { File, Folder }
public enum OverwriteMode { Fail, Replace, Rename }

public sealed record CloudItem(string Root, string Path, string Name, CloudItemKind Kind,
    long? Size = null, DateTimeOffset? Modified = null, string? ETag = null,
    string? VersionId = null, string? ContentType = null,
    IReadOnlyDictionary<string, string>? Metadata = null);
public sealed record CloudPage(IReadOnlyList<CloudItem> Items, string? NextToken);
public sealed record SearchResult(IReadOnlyList<CloudItem> Items, bool Truncated);
public sealed record OperationReceipt(string Operation, string State, IReadOnlyList<CloudItem> Items,
    string? RequestId = null, IReadOnlyDictionary<string, string>? Undo = null);
public sealed record CloudCapabilities(IReadOnlySet<string> Values);
public sealed record OperationOptions(int PageSize = 1000, int Limit = 1000, long? MaxBytes = null,
    OverwriteMode Overwrite = OverwriteMode.Fail, bool Destructive = false, bool Recursive = false);

public enum CloudErrorCode { Authentication, Permission, NotFound, Conflict, Throttled, Quota,
    InvalidConfig, Network, Cancelled, Unsupported, ProviderError, ConfirmationRequired }
public sealed class CloudException(CloudErrorCode code, string message, string? providerCode = null,
    string? requestId = null, Exception? inner = null) : Exception(message, inner)
{
    public CloudErrorCode Code { get; } = code;
    public string? ProviderCode { get; } = providerCode;
    public string? RequestId { get; } = requestId;
}

public interface ICloudStore
{
    Task<CloudCapabilities> TestConnectionAsync(CancellationToken cancellationToken = default);
    Task<IReadOnlyList<CloudItem>> ListRootsAsync(CancellationToken cancellationToken = default);
    Task<CloudPage> ListAsync(string root, string path = "", string? token = null, OperationOptions? options = null, CancellationToken cancellationToken = default);
    Task<CloudItem> StatAsync(string root, string path, CancellationToken cancellationToken = default);
    Task<SearchResult> SearchAsync(string root, string under, string query, OperationOptions? options = null, CancellationToken cancellationToken = default);
    Task DownloadAsync(string root, string path, Stream destination, OperationOptions? options = null, CancellationToken cancellationToken = default);

    /// <summary>Streams the file to <paramref name="file"/> (parent folders are made): a temporary
    /// <c>.zoflib-*.part</c> beside it, then a replace, so a cut or cancelled download never leaves a half file under
    /// the real name. <c>MaxBytes</c> is checked before the transfer.</summary>
    async Task<CloudItem> DownloadToFileAsync(string root, string path, string file, OperationOptions? options = null, CancellationToken cancellationToken = default)
    {
        var item = await StatAsync(root, path, cancellationToken).ConfigureAwait(false);
        if (item.Kind != CloudItemKind.File) throw new CloudException(CloudErrorCode.NotFound, "No such file.");
        if (options?.MaxBytes is long m && item.Size > m) throw new CloudException(CloudErrorCode.Quota, "Object exceeds max_bytes.");
        return await FileDownload.WriteAsync(file, s => DownloadAsync(root, path, s, options, cancellationToken), item, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>Up to <paramref name="length"/> bytes from <paramref name="offset"/>: fewer at the end of the file,
    /// none past it.</summary>
    async Task<byte[]> ReadAsync(string root, string path, long offset, int length, OperationOptions? options = null, CancellationToken cancellationToken = default)
    {
        FileDownload.CheckRange(offset, length);
        var item = await StatAsync(root, path, cancellationToken).ConfigureAwait(false);
        var n = FileDownload.Clamp(item, offset, length);
        if (n == 0) return [];
        using var all = new MemoryStream();
        await DownloadAsync(root, path, all, options, cancellationToken).ConfigureAwait(false);
        return all.GetBuffer().AsSpan((int)offset, n).ToArray();
    }

    /// <summary>A short-lived link a player can stream from (byte ranges work), default 15 minutes, 1 second to 7
    /// days. Anyone holding it can read the file until it expires: never log, show or store it. Stores without signed
    /// links answer <see cref="CloudErrorCode.Unsupported"/>.</summary>
    Task<Uri> SignedLinkAsync(string root, string path, TimeSpan? expiresIn = null, CancellationToken cancellationToken = default) =>
        Task.FromException<Uri>(new CloudException(CloudErrorCode.Unsupported, "This store has no signed links."));

    Task<OperationReceipt> UploadAsync(string root, string path, Stream content, OperationOptions? options = null, CancellationToken cancellationToken = default);
    Task<OperationReceipt> CopyAsync(string root, string path, string to, OperationOptions? options = null, CancellationToken cancellationToken = default);
    Task<OperationReceipt> MoveAsync(string root, string path, string to, OperationOptions? options = null, CancellationToken cancellationToken = default);
    Task<OperationReceipt> DeleteAsync(string root, string path, OperationOptions? options = null, CancellationToken cancellationToken = default);
}
