using System.Buffers.Binary;

namespace WebMusic.Backend.Services;

/// <summary>
/// Fast, header-only audio stream probe for large lossless containers (.flac, .wav).
///
/// Strict boundary validation is enforced:
///   - FLAC: must start with "fLaC", and its FIRST metadata block must be STREAMINFO (type 0)
///     with an exact declared length of 34 bytes, fully contained within both the read buffer and
///     the underlying stream length.
///   - WAV: must have valid "RIFF"/"WAVE" header whose declared RIFF bounds fit within actual
///     stream length, and a "fmt " chunk whose declared bounds fit within both the RIFF payload,
///     the read buffer, and the actual stream length.
///
/// Any truncated, malformed, or non-standard header returns false so the caller seamlessly falls
/// back to TagLib.
/// </summary>
public static class AudioHeaderFastProbe
{
    private const int FlacProbeBytes = 4096;
    private const int WavProbeBytes = 65536;
    private const int FlacStreamInfoLength = 34;
    private const int FlacMinHeaderBytes = 4 + 4 + FlacStreamInfoLength; // "fLaC" + block header + 34B STREAMINFO

    public static bool TryRead(Stream stream, string filePath, out AudioStreamProbe? probe)
    {
        probe = null;
        if (stream == null || !stream.CanRead || !stream.CanSeek) return false;

        var ext = Path.GetExtension(filePath);
        if (ext.Equals(".flac", StringComparison.OrdinalIgnoreCase))
        {
            return TryReadFlac(stream, out probe);
        }
        if (ext.Equals(".wav", StringComparison.OrdinalIgnoreCase))
        {
            return TryReadWav(stream, out probe);
        }
        return false;
    }

    private static bool TryReadFlac(Stream stream, out AudioStreamProbe? probe)
    {
        probe = null;
        var fileLength = stream.Length;
        if (fileLength < FlacMinHeaderBytes) return false;

        stream.Seek(0, SeekOrigin.Begin);
        var buf = new byte[FlacProbeBytes];
        var read = ReadUpTo(stream, buf, buf.Length);
        if (read < FlacMinHeaderBytes) return false;

        // Standard FLAC magic: "fLaC". If an ID3v2 header is prepended, fall back to TagLib.
        if (buf[0] != (byte)'f' || buf[1] != (byte)'L' || buf[2] != (byte)'a' || buf[3] != (byte)'C')
            return false;

        // Per FLAC spec, the FIRST metadata block MUST be STREAMINFO (type 0) of exact length 34.
        var blockType = buf[4] & 0x7F;
        var blockLen = (buf[5] << 16) | (buf[6] << 8) | buf[7];
        if (blockType != 0 || blockLen != FlacStreamInfoLength)
            return false;

        const int offset = 8;
        if (offset + FlacStreamInfoLength > read || offset + FlacStreamInfoLength > fileLength)
            return false;

        var sampleRate = (buf[offset + 10] << 12)
                       | (buf[offset + 11] << 4)
                       | (buf[offset + 12] >> 4);
        var channels = ((buf[offset + 12] >> 1) & 0x07) + 1;
        var bitDepth = (((buf[offset + 12] & 0x01) << 4) | (buf[offset + 13] >> 4)) + 1;
        var totalSamples = ((long)(buf[offset + 13] & 0x0F) << 32)
                         | ((long)buf[offset + 14] << 24)
                         | ((long)buf[offset + 15] << 16)
                         | ((long)buf[offset + 16] << 8)
                         | buf[offset + 17];

        if (sampleRate <= 0 || channels <= 0 || bitDepth <= 0) return false;

        int? bitrateKbps = null;
        if (totalSamples > 0 && fileLength > 0)
        {
            var durationSec = totalSamples / (double)sampleRate;
            if (durationSec > 0)
            {
                var kbps = (int)Math.Round(fileLength * 8.0 / durationSec / 1000.0);
                if (kbps > 0) bitrateKbps = kbps;
            }
        }

        probe = new AudioStreamProbe("Flac Audio", bitrateKbps, sampleRate, bitDepth, channels);
        return true;
    }

    private static bool TryReadWav(Stream stream, out AudioStreamProbe? probe)
    {
        probe = null;
        var fileLength = stream.Length;
        if (fileLength < 36) return false;

        stream.Seek(0, SeekOrigin.Begin);
        var buf = new byte[WavProbeBytes];
        var read = ReadUpTo(stream, buf, buf.Length);
        if (read < 36) return false;

        // Standard RIFF/WAVE header.
        if (buf[0] != (byte)'R' || buf[1] != (byte)'I' || buf[2] != (byte)'F' || buf[3] != (byte)'F' ||
            buf[8] != (byte)'W' || buf[9] != (byte)'A' || buf[10] != (byte)'V' || buf[11] != (byte)'E')
        {
            return false;
        }

        // Validate RIFF declared size against minimum WAVE size (28 = "WAVE" + 8B fmt header + 16B fmt body)
        // and actual file length (reject truncated files where declared RIFF extends past EOF).
        var riffPayloadSize = BinaryPrimitives.ReadUInt32LittleEndian(buf.AsSpan(4, 4));
        if (riffPayloadSize < 28) return false;
        var riffEnd = 8L + riffPayloadSize;
        if (riffEnd > fileLength) return false;

        var scanLimit = (int)Math.Min(read, riffEnd);
        var offset = 12;
        while (offset + 8 <= scanLimit)
        {
            var isFmt = buf[offset] == (byte)'f'
                     && buf[offset + 1] == (byte)'m'
                     && buf[offset + 2] == (byte)'t'
                     && buf[offset + 3] == (byte)' ';
            var chunkSize = BinaryPrimitives.ReadUInt32LittleEndian(buf.AsSpan(offset + 4, 4));
            var chunkDataStart = (long)offset + 8;
            var chunkDataEnd = chunkDataStart + chunkSize;

            // Every chunk encountered must fit within the declared RIFF boundary and actual file length.
            if (chunkDataEnd > riffEnd || chunkDataEnd > fileLength) return false;

            if (isFmt)
            {
                if (chunkSize < 16 || chunkDataEnd > scanLimit) return false;

                var body = (int)chunkDataStart;
                var audioFormat = BinaryPrimitives.ReadUInt16LittleEndian(buf.AsSpan(body, 2));
                // Fast-path standard uncompressed PCM (1) and IEEE Float (3); let TagLib handle exotic codecs.
                if (audioFormat != 1 && audioFormat != 3) return false;

                var channels = (int)BinaryPrimitives.ReadUInt16LittleEndian(buf.AsSpan(body + 2, 2));
                var sampleRate = (int)BinaryPrimitives.ReadUInt32LittleEndian(buf.AsSpan(body + 4, 4));
                var byteRate = BinaryPrimitives.ReadUInt32LittleEndian(buf.AsSpan(body + 8, 4));
                var bitDepth = (int)BinaryPrimitives.ReadUInt16LittleEndian(buf.AsSpan(body + 14, 2));

                if (sampleRate <= 0 || channels <= 0 || bitDepth <= 0) return false;

                int? bitrateKbps = null;
                if (byteRate > 0)
                {
                    bitrateKbps = (int)Math.Round(byteRate * 8.0 / 1000.0);
                }
                else
                {
                    bitrateKbps = (int)Math.Round(sampleRate * (double)channels * bitDepth / 1000.0);
                }
                if (bitrateKbps <= 0) bitrateKbps = null;

                var codec = audioFormat == 3 ? "IEEE Float Audio" : "PCM Audio";
                probe = new AudioStreamProbe(codec, bitrateKbps, sampleRate, bitDepth, channels);
                return true;
            }

            // RIFF chunks are word-aligned (2-byte boundary).
            var advance = (long)chunkSize + (chunkSize & 1u);
            var nextOffset = chunkDataStart + advance;
            if (nextOffset <= offset || nextOffset > scanLimit) break;
            offset = (int)nextOffset;
        }

        return false;
    }

    private static int ReadUpTo(Stream stream, byte[] buffer, int maxBytes)
    {
        var total = 0;
        while (total < maxBytes)
        {
            var n = stream.Read(buffer, total, maxBytes - total);
            if (n <= 0) break;
            total += n;
        }
        return total;
    }
}
