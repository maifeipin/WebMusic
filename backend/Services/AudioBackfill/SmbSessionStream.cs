using SMBLibrary;
using SMBLibrary.Client;

namespace WebMusic.Backend.Services;

/// <summary>
/// Shared classifier for SMB NTStatus codes so both SmbSessionStream (handle cleanup on dispose)
/// and AudioBackfillService (session rebuild &amp; retry backoff) make identical decisions about
/// whether the underlying SMB session is suspect and about to be discarded.
/// </summary>
public static class SmbSessionErrorClassifier
{
    private static readonly HashSet<string> SessionSuspectStatuses = new(StringComparer.Ordinal)
    {
        "STATUS_IO_TIMEOUT",
        "STATUS_IO_DEVICE_ERROR",
        "STATUS_BAD_NETWORK_PATH",
        "STATUS_NETWORK_NAME_DELETED",
        "STATUS_NETWORK_UNREACHABLE",
        "STATUS_CONNECTION_DISCONNECTED",
        "STATUS_USER_SESSION_DELETED",
        "STATUS_UNEXPECTED_NETWORK_ERROR"
    };

    private static readonly HashSet<NTStatus> NotFoundStatuses = new()
    {
        NTStatus.STATUS_OBJECT_NAME_NOT_FOUND,
        NTStatus.STATUS_OBJECT_PATH_NOT_FOUND,
        NTStatus.STATUS_NO_SUCH_FILE
    };

    private static readonly HashSet<NTStatus> AccessDeniedStatuses = new()
    {
        NTStatus.STATUS_ACCESS_DENIED,
        NTStatus.STATUS_SHARING_VIOLATION,
        NTStatus.STATUS_PRIVILEGE_NOT_HELD,
        NTStatus.STATUS_LOGON_FAILURE
    };

    public static bool IsSessionSuspect(NTStatus status) =>
        SessionSuspectStatuses.Contains(status.ToString());

    public static bool IsNotFound(NTStatus status) =>
        NotFoundStatuses.Contains(status);

    public static bool IsAccessDenied(NTStatus status) =>
        AccessDeniedStatuses.Contains(status);
}

/// <summary>
/// An SMB operation returned a non-success NTStatus. The raw status is preserved so the caller can
/// classify the failure as transient (retry on a later run) or permanent (stop retrying).
/// </summary>
public sealed class SmbStatusException : IOException
{
    public NTStatus Status { get; }

    public SmbStatusException(NTStatus status, string operation)
        : base($"SMB {operation} failed: {status}")
    {
        Status = status;
    }
}

/// <summary>
/// Read-only stream over a file on an ALREADY-ESTABLISHED SMB session.
///
/// This stream deliberately does NOT disconnect on dispose: the session is owned by the backfill
/// run and reused across a whole batch. Only the per-file handle is closed here — EXCEPT when the
/// stream recorded a session-suspect error (shared with <see cref="SmbSessionErrorClassifier"/>),
/// where the caller is discarding the stalled session anyway and calling CloseFile would incur a
/// second full timeout. Normal file-level errors still close the handle cleanly.
/// </summary>
public sealed class SmbSessionStream : Stream
{
    private const int MaxChunk = 65536;

    private readonly Func<object, long, int, (NTStatus Status, byte[]? Data)> _readOp;
    private readonly Action<object> _closeOp;
    private object? _handle;
    private long _position;
    private readonly long _length;
    private bool _disposed;

    /// <summary>
    /// Last NTStatus that made an operation fail, or null if none did.
    /// </summary>
    public NTStatus? LastError { get; private set; }

    public SmbSessionStream(SMB2FileStore store, string uncPath)
    {
        if (store == null) throw new ArgumentNullException(nameof(store));

        var status = store.CreateFile(
            out _handle, out _,
            uncPath,
            AccessMask.GENERIC_READ,
            SMBLibrary.FileAttributes.Normal,
            ShareAccess.Read,
            CreateDisposition.FILE_OPEN,
            CreateOptions.FILE_NON_DIRECTORY_FILE,
            null);

        if (status != NTStatus.STATUS_SUCCESS)
        {
            _handle = null;
            LastError = status;
            throw new SmbStatusException(status, "CreateFile");
        }

        var infoStatus = store.GetFileInformation(
            out FileInformation info, _handle, FileInformationClass.FileStandardInformation);
        if (infoStatus == NTStatus.STATUS_SUCCESS && info is FileStandardInformation std)
        {
            _length = std.EndOfFile;
        }
        else
        {
            _length = 0;
        }

        _readOp = (handle, pos, want) =>
        {
            var st = store.ReadFile(out byte[] data, handle, pos, want);
            return (st, data);
        };
        _closeOp = handle => store.CloseFile(handle);
    }

    /// <summary>Internal constructor for deterministic unit testing of Read/Dispose handle cleanup.</summary>
    internal SmbSessionStream(
        object handle,
        long length,
        Func<object, long, int, (NTStatus Status, byte[]? Data)> readOp,
        Action<object> closeOp)
    {
        _handle = handle ?? throw new ArgumentNullException(nameof(handle));
        _length = length;
        _readOp = readOp ?? throw new ArgumentNullException(nameof(readOp));
        _closeOp = closeOp ?? throw new ArgumentNullException(nameof(closeOp));
    }

    public override bool CanRead => true;
    public override bool CanSeek => true;
    public override bool CanWrite => false;
    public override long Length => _length;

    public override long Position
    {
        get => _position;
        set => Seek(value, SeekOrigin.Begin);
    }

    public override void Flush() { }

    public override int Read(byte[] buffer, int offset, int count)
    {
        if (_handle == null) throw new ObjectDisposedException(nameof(SmbSessionStream));
        if (count <= 0) return 0;

        var total = 0;
        while (total < count)
        {
            var want = Math.Min(count - total, MaxChunk);
            var (status, data) = _readOp(_handle, _position, want);

            if (status == NTStatus.STATUS_END_OF_FILE) break;

            if (status != NTStatus.STATUS_SUCCESS)
            {
                LastError = status;
                throw new SmbStatusException(status, "ReadFile");
            }

            if (data == null || data.Length == 0) break;

            Array.Copy(data, 0, buffer, offset + total, data.Length);
            total += data.Length;
            _position += data.Length;

            if (data.Length < want) break;
        }

        return total;
    }

    public override long Seek(long offset, SeekOrigin origin)
    {
        var next = origin switch
        {
            SeekOrigin.Begin => offset,
            SeekOrigin.Current => _position + offset,
            SeekOrigin.End => _length + offset,
            _ => throw new ArgumentOutOfRangeException(nameof(origin))
        };
        _position = Math.Max(0, next);
        return _position;
    }

    public override void SetLength(long value) => throw new NotSupportedException();
    public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();

    protected override void Dispose(bool disposing)
    {
        if (!_disposed)
        {
            _disposed = true;
            if (_handle != null)
            {
                // Skip CloseFile ONLY when the recorded error proves the SMB session itself is
                // suspect and will be discarded. Normal file-level errors still close the handle.
                var skipClose = LastError is NTStatus st && SmbSessionErrorClassifier.IsSessionSuspect(st);
                if (!skipClose)
                {
                    try { _closeOp(_handle); }
                    catch { /* session teardown cleans up whatever is left */ }
                }
                _handle = null;
            }
        }
        base.Dispose(disposing);
    }
}
