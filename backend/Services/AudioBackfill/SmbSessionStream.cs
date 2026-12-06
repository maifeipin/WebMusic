using SMBLibrary;
using SMBLibrary.Client;

namespace WebMusic.Backend.Services;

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
/// Why this type exists instead of <see cref="ISmbService.OpenFile"/>:
///   OpenFile() builds a brand-new SMB session for every single file, and SmbFileStream.Dispose()
///   calls client.Disconnect(). For a 137k-file backfill that means 137k TCP connects + protocol
///   negotiation + session setup + tree connect. Measured cost was ~3 s per file, and the resulting
///   session churn produced a 40-70% STATUS_IO_TIMEOUT rate on the NAS. Reusing one session per
///   batch measured 2.8% on the same file set.
///
/// This stream deliberately does NOT disconnect on dispose: the session is owned by the backfill
/// run and reused across a whole batch. Only the per-file handle is closed here, always.
///
/// ShareAccess.Read is kept (not None) for the same reason SmbFileStream uses it: the player and
/// the "play and cache" downloader open the same file concurrently, and an exclusive handle turns
/// into STATUS_SHARING_VIOLATION -> null -> HTTP 404.
/// </summary>
public sealed class SmbSessionStream : Stream
{
    /// <summary>
    /// Cap on a single SMB ReadFile request. TagLib occasionally asks for very large spans; issuing
    /// one huge read is both slower to recover from and more likely to hit a server-side timeout.
    /// </summary>
    private const int MaxChunk = 65536;

    private readonly SMB2FileStore _store;
    private object? _handle;
    private long _position;
    private readonly long _length;
    private bool _disposed;

    /// <summary>
    /// Last NTStatus that made an operation fail, or null if none did.
    ///
    /// This exists because TagLib catches exceptions from the underlying stream and rethrows its own
    /// (e.g. CorruptFileException). Without this flag a transient SMB timeout surfacing during a
    /// TagLib parse would be misclassified as "file is corrupt" and permanently stamped as checked.
    /// The caller always consults this before trusting the exception type it caught.
    /// </summary>
    public NTStatus? LastError { get; private set; }

    public SmbSessionStream(SMB2FileStore store, string uncPath)
    {
        _store = store ?? throw new ArgumentNullException(nameof(store));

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
            // Length is only used for SeekOrigin.End; TagLib does not depend on it for header reads.
            _length = 0;
        }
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
            var status = _store.ReadFile(out byte[] data, _handle, _position, want);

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

            // Short read: hand what we have back to the caller rather than spinning on the server.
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
                // When an SMB RPC already failed (especially STATUS_IO_TIMEOUT), issuing CloseFile on
                // the same stalled session triggers a second full timeout wait. Skip CloseFile and let
                // the caller's session reconnect/teardown release server-side handles.
                if (LastError == null)
                {
                    try { _store.CloseFile(_handle); }
                    catch { /* session teardown cleans up whatever is left */ }
                }
                _handle = null;
            }
        }
        base.Dispose(disposing);
    }
}
