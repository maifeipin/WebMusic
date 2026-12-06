using System.Buffers.Binary;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

public class AudioHeaderFastProbeTests
{
    [Fact]
    public void TryRead_ParsesStandardFlacStreamInfo_WithoutReadingFullFile()
    {
        // Build minimal fLaC + 34-byte STREAMINFO block: 96000 Hz, 2 ch, 24 bit, 96000 * 10 samples (10s)
        var bytes = new byte[1024];
        bytes[0] = (byte)'f';
        bytes[1] = (byte)'L';
        bytes[2] = (byte)'a';
        bytes[3] = (byte)'C';
        bytes[4] = 0x80; // last metadata block, type 0 (STREAMINFO)
        bytes[5] = 0x00;
        bytes[6] = 0x00;
        bytes[7] = 34;

        const int sampleRate = 96000;
        const int channels = 2;
        const int bitDepth = 24;
        const long totalSamples = 960_000; // 10 seconds

        // Bytes 10..17 inside STREAMINFO (starting at offset 8)
        var o = 8;
        bytes[o + 10] = (byte)(sampleRate >> 12);
        bytes[o + 11] = (byte)((sampleRate >> 4) & 0xFF);
        bytes[o + 12] = (byte)(((sampleRate & 0x0F) << 4) | (((channels - 1) & 0x07) << 1) | (((bitDepth - 1) >> 4) & 0x01));
        bytes[o + 13] = (byte)((((bitDepth - 1) & 0x0F) << 4) | (int)((totalSamples >> 32) & 0x0F));
        bytes[o + 14] = (byte)((totalSamples >> 24) & 0xFF);
        bytes[o + 15] = (byte)((totalSamples >> 16) & 0xFF);
        bytes[o + 16] = (byte)((totalSamples >> 8) & 0xFF);
        bytes[o + 17] = (byte)(totalSamples & 0xFF);

        using var ms = new MemoryStream(bytes);
        var ok = AudioHeaderFastProbe.TryRead(ms, "music/test.flac", out var probe);

        Assert.True(ok);
        Assert.NotNull(probe);
        Assert.Equal("Flac Audio", probe!.Codec);
        Assert.Equal(96000, probe.SampleRateHz);
        Assert.Equal(2, probe.Channels);
        Assert.Equal(24, probe.BitDepth);
        Assert.NotNull(probe.BitrateKbps);
    }

    [Fact]
    public void TryRead_ReturnsFalseForId3PrependedFlac_SoCallerFallsBackToTagLib()
    {
        var bytes = new byte[128];
        bytes[0] = (byte)'I';
        bytes[1] = (byte)'D';
        bytes[2] = (byte)'3';

        using var ms = new MemoryStream(bytes);
        var ok = AudioHeaderFastProbe.TryRead(ms, "music/id3.flac", out var probe);

        Assert.False(ok);
        Assert.Null(probe);
    }

    [Fact]
    public void TryRead_ParsesStandardWavPcmFmtChunk()
    {
        // Build RIFF/WAVE + JUNK(4 bytes) + fmt (16 bytes): PCM, 2 ch, 44100 Hz, 16 bit, byteRate 176400
        var bytes = new byte[128];
        "RIFF"u8.CopyTo(bytes.AsSpan(0, 4));
        BinaryPrimitives.WriteUInt32LittleEndian(bytes.AsSpan(4, 4), 120);
        "WAVE"u8.CopyTo(bytes.AsSpan(8, 4));

        // Preceding JUNK chunk to verify subchunk walking
        "JUNK"u8.CopyTo(bytes.AsSpan(12, 4));
        BinaryPrimitives.WriteUInt32LittleEndian(bytes.AsSpan(16, 4), 4);

        // fmt  chunk at offset 24
        "fmt "u8.CopyTo(bytes.AsSpan(24, 4));
        BinaryPrimitives.WriteUInt32LittleEndian(bytes.AsSpan(28, 4), 16);
        BinaryPrimitives.WriteUInt16LittleEndian(bytes.AsSpan(32, 2), 1);       // PCM
        BinaryPrimitives.WriteUInt16LittleEndian(bytes.AsSpan(34, 2), 2);       // 2 ch
        BinaryPrimitives.WriteUInt32LittleEndian(bytes.AsSpan(36, 4), 44100);   // 44.1 kHz
        BinaryPrimitives.WriteUInt32LittleEndian(bytes.AsSpan(40, 4), 176400);  // 1411.2 kbps
        BinaryPrimitives.WriteUInt16LittleEndian(bytes.AsSpan(44, 2), 4);       // blockAlign
        BinaryPrimitives.WriteUInt16LittleEndian(bytes.AsSpan(46, 2), 16);      // 16 bit

        using var ms = new MemoryStream(bytes);
        var ok = AudioHeaderFastProbe.TryRead(ms, "music/test.wav", out var probe);

        Assert.True(ok);
        Assert.NotNull(probe);
        Assert.Equal("PCM Audio", probe!.Codec);
        Assert.Equal(44100, probe.SampleRateHz);
        Assert.Equal(2, probe.Channels);
        Assert.Equal(16, probe.BitDepth);
        Assert.Equal(1411, probe.BitrateKbps);
    }

    [Fact]
    public void TryRead_ReturnsFalseForMp3()
    {
        using var ms = new MemoryStream(new byte[64]);
        var ok = AudioHeaderFastProbe.TryRead(ms, "music/song.mp3", out var probe);

        Assert.False(ok);
        Assert.Null(probe);
    }
}
