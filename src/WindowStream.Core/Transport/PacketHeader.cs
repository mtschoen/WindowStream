using System.Buffers.Binary;

namespace WindowStream.Core.Transport;

/// <summary>
/// The 28-byte wire header on every video datagram, all fields big-endian:
/// [0,4) magic 'WSTR', [4,8) streamId, [8,12) sequence, [12,20) presentation timestamp in
/// microseconds, [20] flags, [21] reserved zero, [22,24) fragmentIndex, [24,26) fragmentTotal,
/// [26,28) reserved zero. The viewer's PacketHeader.kt mirrors this layout byte for byte.
/// </summary>
public readonly record struct PacketHeader(
    uint StreamId,
    uint Sequence,
    ulong PresentationTimestampMicroseconds,
    PacketFlags Flags,
    ushort FragmentIndex,
    ushort FragmentTotal)
{
    public const int HeaderByteLength = 28;
    public const int MaximumPayloadByteLength = 1200;
    public const uint MagicValue = 0x57535452; // 'WSTR'

    public PacketHeader(
        int StreamId,
        int Sequence,
        long PresentationTimestampMicroseconds,
        PacketFlags Flags,
        int FragmentIndex,
        int FragmentTotal)
        : this(
            checked((uint)StreamId),
            checked((uint)Sequence),
            checked((ulong)PresentationTimestampMicroseconds),
            Flags,
            checked((ushort)FragmentIndex),
            checked((ushort)FragmentTotal))
    {
        if (FragmentTotal <= 0)
        {
            throw new ArgumentOutOfRangeException(nameof(FragmentTotal), FragmentTotal, "fragmentTotal must be at least 1");
        }
        if ((uint)FragmentIndex >= (uint)FragmentTotal)
        {
            throw new ArgumentOutOfRangeException(nameof(FragmentIndex), FragmentIndex, $"fragmentIndex must be less than fragmentTotal {FragmentTotal}");
        }
    }

    public bool IsIdrFrame => (Flags & PacketFlags.IdrFrame) != 0;
    public bool IsLastFragment => (Flags & PacketFlags.LastFragment) != 0;

    public void WriteTo(Span<byte> destination)
    {
        if (destination.Length < HeaderByteLength)
        {
            throw new ArgumentException(
                $"destination must be at least {HeaderByteLength} bytes, got {destination.Length}",
                nameof(destination));
        }
        BinaryPrimitives.WriteUInt32BigEndian(destination[..4], MagicValue);
        BinaryPrimitives.WriteUInt32BigEndian(destination[4..8], StreamId);
        BinaryPrimitives.WriteUInt32BigEndian(destination[8..12], Sequence);
        BinaryPrimitives.WriteUInt64BigEndian(destination[12..20], PresentationTimestampMicroseconds);
        destination[20] = (byte)Flags;
        destination[21] = 0x00;
        BinaryPrimitives.WriteUInt16BigEndian(destination[22..24], FragmentIndex);
        BinaryPrimitives.WriteUInt16BigEndian(destination[24..26], FragmentTotal);
        destination[26] = 0x00;
        destination[27] = 0x00;
    }

    public static PacketHeader Parse(ReadOnlySpan<byte> source)
    {
        if (source.Length < HeaderByteLength)
        {
            throw new MalformedPacketException(
                $"packet is {source.Length} bytes, minimum is {HeaderByteLength}");
        }
        var magic = BinaryPrimitives.ReadUInt32BigEndian(source[..4]);
        if (magic != MagicValue)
        {
            throw new MalformedPacketException($"unexpected magic: 0x{magic:X8}");
        }
        var streamId = BinaryPrimitives.ReadUInt32BigEndian(source[4..8]);
        var sequence = BinaryPrimitives.ReadUInt32BigEndian(source[8..12]);
        var presentationTimestamp = BinaryPrimitives.ReadUInt64BigEndian(source[12..20]);
        var flags = source[20];
        var fragmentIndex = BinaryPrimitives.ReadUInt16BigEndian(source[22..24]);
        var fragmentTotal = BinaryPrimitives.ReadUInt16BigEndian(source[24..26]);
        if (fragmentTotal == 0)
        {
            throw new MalformedPacketException("fragmentTotal must be at least 1");
        }
        if (fragmentIndex >= fragmentTotal)
        {
            throw new MalformedPacketException(
                $"fragmentIndex {fragmentIndex} is not less than fragmentTotal {fragmentTotal}");
        }
        return new PacketHeader(
            StreamId: streamId,
            Sequence: sequence,
            PresentationTimestampMicroseconds: presentationTimestamp,
            Flags: (PacketFlags)flags,
            FragmentIndex: fragmentIndex,
            FragmentTotal: fragmentTotal);
    }
}
