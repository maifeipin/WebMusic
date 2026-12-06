using SMBLibrary;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

public class SmbSessionStreamTests
{
    [Theory]
    [InlineData(NTStatus.STATUS_IO_TIMEOUT)]
    [InlineData(NTStatus.STATUS_USER_SESSION_DELETED)]
    [InlineData(NTStatus.STATUS_NETWORK_NAME_DELETED)]
    public void Dispose_SkipsCloseFile_WhenSessionIsSuspect(NTStatus sessionStatus)
    {
        var closeCalls = 0;
        var stream = new SmbSessionStream(
            handle: new object(),
            length: 1024,
            readOp: (_, _, _) => (sessionStatus, Array.Empty<byte>()),
            closeOp: _ => closeCalls++);

        Assert.Throws<SmbStatusException>(() => stream.Read(new byte[16], 0, 16));
        Assert.Equal(sessionStatus, stream.LastError);
        Assert.True(SmbSessionErrorClassifier.IsSessionSuspect(sessionStatus));

        stream.Dispose();

        Assert.Equal(0, closeCalls);
    }

    [Theory]
    [InlineData(NTStatus.STATUS_ACCESS_DENIED)]
    [InlineData(NTStatus.STATUS_DATA_ERROR)]
    [InlineData(NTStatus.STATUS_FILE_LOCK_CONFLICT)]
    public void Dispose_StillCallsCloseFile_OnFileLevelReadError(NTStatus fileLevelStatus)
    {
        var closeCalls = 0;
        var stream = new SmbSessionStream(
            handle: new object(),
            length: 1024,
            readOp: (_, _, _) => (fileLevelStatus, Array.Empty<byte>()),
            closeOp: _ => closeCalls++);

        Assert.Throws<SmbStatusException>(() => stream.Read(new byte[16], 0, 16));
        Assert.Equal(fileLevelStatus, stream.LastError);
        Assert.False(SmbSessionErrorClassifier.IsSessionSuspect(fileLevelStatus));

        stream.Dispose();

        Assert.Equal(1, closeCalls);
    }

    [Fact]
    public void Dispose_CallsCloseFileOnce_OnNormalRead()
    {
        var closeCalls = 0;
        var stream = new SmbSessionStream(
            handle: new object(),
            length: 4,
            readOp: (_, _, _) => (NTStatus.STATUS_SUCCESS, new byte[] { 1, 2, 3, 4 }),
            closeOp: _ => closeCalls++);

        var buf = new byte[4];
        var read = stream.Read(buf, 0, 4);
        Assert.Equal(4, read);
        Assert.Null(stream.LastError);

        stream.Dispose();
        stream.Dispose();

        Assert.Equal(1, closeCalls);
    }
}
