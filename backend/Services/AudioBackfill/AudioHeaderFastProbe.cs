using System.Buffers.Binary;

namespace WebMusic.Backend.Services;

/// <summary>
/// Fast, header-only audio stream probe for large lossless containers (.flac, .wav).
///
/// Why this exists:
///   TagLib.File.Create() parses full metadata including embedded album art (130-876 KB id3 chunks
///   at the end of 45-77 MB WAVs, or PICTURE blocks + EOF ID3v1 seeks on 30-60 MB FLACs). Over SMB
///   against spinning HDDs under contention, those 15-30+ synchronous RPCs and cold EOF seeks push
///   latency over the SMB2 response timeout.
///
///   AudioBackfillService only needs stream properties (codec, bitrate, sample rate, bit depth,
///   channels), which live in the first 4 KB of FLAC (STREAMINFO) and first 64 KB of WAV (fmt ).
///   When the header is non-standard (e.g. ID3-prepended FLAC, compressed WAV, or fmt after 64 KB),
///   this probe returns false and the caller seamlessly falls back to TagLib.
/// </summary>
public static class AudioHeaderFastProbe
{
    private const int FlacProbeBytes = 4096;
    private const int WavProbeBytes = 65536;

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
        stream.Seek(0, SeekOrigin.Begin);
        var buf = new byte[FlacProbeBytes];
        var read = ReadUpTo(stream, buf, buf.Length);
        if (read < 42) return false;

        // Standard FLAC magic: "fLaC". If an ID3v2 header is prepended, fall back to TagLib.
        if (buf[0] != (byte)'f' || buf[1] != (byte)'L' || buf[2] != (byte)'a' || buf[3] != (byte)'C')
            return false;

        var offset = 4;
        while (offset + 4 <= read)
        {
            var headerByte = buf[offset];
            var isLast = (headerByte & 0x80) != 0;
            var blockType = headerByte & 0x7F;
            var blockLen = (buf[offset + 1] << 16) | (buf[offset + 2] << 8) | buf[offset + 3];
            offset += 4;

            if (blockType == 0) // STREAMINFO
            {
                if (blockLen < 18 || offset + 18 > read) return false;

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
                if (totalSamples > 0 && stream.Length > 0)
                {
                    var durationSec = totalSamples / (double)sampleRate;
                    if (durationSec > 0)
                    {
                        var kbps = (int)Math.Round(stream.Length * 8.0 / durationSec / 1000.0);
                        if (kbps > 0) bitrateKbps = kbps;
                    }
                }

                probe = new AudioStreamProbe("Flac Audio", bitrateKbps, sampleRate, bitDepth, channels);
                return true;
            }

            if (isLast || blockLen < 0 || offset + blockLen > read) break;
            offset += blockLen;
        }

        return false;
    }

    private static bool TryReadWav(Stream stream, out AudioStreamProbe? probe)
    {
        probe = null;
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

        var offset = 12;
        while (offset + 8 <= read)
        {
            var isFmt = buf[offset] == (byte)'f'
                     && buf[offset + 1] == (byte)'m'
                     && buf[offset + 2] == (byte)'t'
                     && buf[offset + 3] == (byte)' ';
            var chunkSize = BinaryPrimitives.ReadUInt32LittleEndian(buf.AsSpan(offset + 4, 4));
            offset += 8;

            if (isFmt)
            {
                if (chunkSize < 16 || offset + 16 > read) return false;

                var audioFormat = BinaryPrimitives.ReadUInt16LittleEndian(buf.AsSpan(offset, 2));
                // Fast-path standard uncompressed PCM (1) and IEEE Float (3); let TagLib handle exotic codecs.
                if (audioFormat != 1 && audioFormat != 3) return false;

                var channels = (int)BinaryPrimitives.ReadUInt16LittleEndian(buf.AsSpan(offset + 2, 2));
                var sampleRate = (int)BinaryPrimitives.ReadUInt32LittleEndian(buf.AsSpan(offset + 4, 4));
                var byteRate = BinaryPrimitives.ReadUInt32LittleEndian(buf.AsSpan(offset + 8, 4));
                var bitDepth = (int)BinaryPrimitives.ReadUInt16LittleEndian(buf.AsSpan(offset + 14, 2));

                if (sampleRate <= 0 || channels <= 0) return false;

                int? bitrateKbps = null;
                if (byteRate > 0)
                {
                    bitrateKbps = (int)Math.Round(byteRate * 8.0 / 1000.0);
                }
                else if (bitDepth > 0)
                {
                    bitrateKbps = (int)Math.Round(sampleRate * (double)channels * bitDepth / 1000.0);
                }
                if (bitrateKbps <= 0) bitrateKbps = null;

                var codec = audioFormat == 3 ? "IEEE Float Audio" : "PCM Audio";
                probe = new AudioStreamProbe(
                    codec,
                    bitrateKbps,
                    sampleRate,
                    bitDepth > 0 ? bitDepth : null,
                    channels);
                return true;
            }

            // RIFF chunks are word-aligned (2-byte boundary).
            var advance = (long)chunkSize + (chunkSize & 1u);
            if (advance <= 0 || offset + advance > read) break;
            offset += (int)advance;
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
