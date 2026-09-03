using WindowStream.Core.Transport;
using Xunit;

namespace WindowStream.Core.Tests.Transport;

public sealed class PacketHeaderTests
{
    [Fact]
    public void WriteProducesExpectedByteLayout()
    {
        var buffer = new byte[PacketHeader.HeaderByteLength];
        PacketHeader header = new(
            StreamId: 0x01020304,
            Sequence: 0x10203040,
            PresentationTimestampMicroseconds: 0x1122334455667788,
            Flags: PacketFlags.IdrFrame | PacketFlags.LastFragment,
            FragmentIndex: 0x0102,
            FragmentTotal: 0x0103);
        header.WriteTo(buffer);

        // magic 'WSTR' = 0x57535452
        Assert.Equal(0x57, buffer[0]);
        Assert.Equal(0x53, buffer[1]);
        Assert.Equal(0x54, buffer[2]);
        Assert.Equal(0x52, buffer[3]);
        Assert.Equal(0x01, buffer[4]);
        Assert.Equal(0x02, buffer[5]);
        Assert.Equal(0x03, buffer[6]);
        Assert.Equal(0x04, buffer[7]);
        Assert.Equal(0x10, buffer[8]);
        Assert.Equal(0x20, buffer[9]);
        Assert.Equal(0x30, buffer[10]);
        Assert.Equal(0x40, buffer[11]);
        Assert.Equal(0x11, buffer[12]);
        Assert.Equal(0x22, buffer[13]);
        Assert.Equal(0x33, buffer[14]);
        Assert.Equal(0x44, buffer[15]);
        Assert.Equal(0x55, buffer[16]);
        Assert.Equal(0x66, buffer[17]);
        Assert.Equal(0x77, buffer[18]);
        Assert.Equal(0x88, buffer[19]);
        Assert.Equal(0x03, buffer[20]);  // flags: IDR | LAST
        Assert.Equal(0x00, buffer[21]);  // reserved
        Assert.Equal(0x01, buffer[22]);  // fragmentIndex high byte
        Assert.Equal(0x02, buffer[23]);  // fragmentIndex low byte
        Assert.Equal(0x01, buffer[24]);  // fragmentTotal high byte
        Assert.Equal(0x03, buffer[25]);  // fragmentTotal low byte
        Assert.Equal(0x00, buffer[26]);  // reserved
        Assert.Equal(0x00, buffer[27]);  // reserved
    }

    [Fact]
    public void WriteAndParseRoundTripFragmentCountsAboveAByte()
    {
        var buffer = new byte[PacketHeader.HeaderByteLength];
        PacketHeader original = new(
            StreamId: 11,
            Sequence: 22,
            PresentationTimestampMicroseconds: 33_000,
            Flags: PacketFlags.LastFragment,
            FragmentIndex: 299,
            FragmentTotal: 300);
        original.WriteTo(buffer);

        var parsed = PacketHeader.Parse(buffer);
        Assert.Equal(original, parsed);
        Assert.Equal(299, (int)parsed.FragmentIndex);
        Assert.Equal(300, (int)parsed.FragmentTotal);
    }

    [Fact]
    public void ParseRecoversWrittenValues()
    {
        var buffer = new byte[PacketHeader.HeaderByteLength + 5];
        PacketHeader original = new(
            StreamId: 7,
            Sequence: 9001,
            PresentationTimestampMicroseconds: 1_234_567_890,
            Flags: PacketFlags.IdrFrame,
            FragmentIndex: 0,
            FragmentTotal: 1);
        original.WriteTo(buffer);
        var parsed = PacketHeader.Parse(buffer);
        Assert.Equal(original, parsed);
    }

    [Fact]
    public void IsIdrFrameAndIsLastFragmentReflectFlags()
    {
        var idrOnly = MakeHeader(PacketFlags.IdrFrame, fragmentIndex: 0, fragmentTotal: 1);
        var lastOnly = MakeHeader(PacketFlags.LastFragment, fragmentIndex: 0, fragmentTotal: 1);
        var both = MakeHeader(PacketFlags.IdrFrame | PacketFlags.LastFragment, 0, 1);
        var none = MakeHeader(PacketFlags.None, 0, 1);
        Assert.True(idrOnly.IsIdrFrame);
        Assert.False(idrOnly.IsLastFragment);
        Assert.False(lastOnly.IsIdrFrame);
        Assert.True(lastOnly.IsLastFragment);
        Assert.True(both.IsIdrFrame);
        Assert.True(both.IsLastFragment);
        Assert.False(none.IsIdrFrame);
        Assert.False(none.IsLastFragment);
    }

    [Fact]
    public void ParseRejectsShortBuffer()
    {
        Assert.Throws<MalformedPacketException>(
            () => PacketHeader.Parse(new byte[PacketHeader.HeaderByteLength - 1]));
    }

    [Fact]
    public void ParseRejectsWrongMagic()
    {
        var buffer = new byte[PacketHeader.HeaderByteLength];
        buffer[0] = 0x00; buffer[1] = 0x00; buffer[2] = 0x00; buffer[3] = 0x00;
        buffer[25] = 0x01;  // fragmentTotal low byte; magic is checked first either way.
        Assert.Throws<MalformedPacketException>(() => PacketHeader.Parse(buffer));
    }

    [Fact]
    public void ParseRejectsZeroFragmentTotal()
    {
        var buffer = new byte[PacketHeader.HeaderByteLength];
        new PacketHeader(1, 1, 1, PacketFlags.None, FragmentIndex: 0, FragmentTotal: 1).WriteTo(buffer);
        buffer[25] = 0x00;
        Assert.Throws<MalformedPacketException>(() => PacketHeader.Parse(buffer));
    }

    [Fact]
    public void ParseRejectsFragmentIndexAtOrAboveTotal()
    {
        var buffer = new byte[PacketHeader.HeaderByteLength];
        new PacketHeader(1, 1, 1, PacketFlags.None, FragmentIndex: 0, FragmentTotal: 1).WriteTo(buffer);
        buffer[23] = 0x05;  // fragmentIndex low byte
        buffer[25] = 0x03;  // fragmentTotal low byte
        Assert.Throws<MalformedPacketException>(() => PacketHeader.Parse(buffer));
    }

    [Fact]
    public void WriteRejectsShortBuffer()
    {
        var header = MakeHeader(PacketFlags.None, 0, 1);
        Assert.Throws<ArgumentException>(() => header.WriteTo(new byte[PacketHeader.HeaderByteLength - 1]));
    }

    [Fact]
    public void ConstructorRejectsFragmentIndexAtOrAboveTotal()
    {
        Assert.Throws<ArgumentOutOfRangeException>(
            () => new PacketHeader(1, 1, 1, PacketFlags.None, FragmentIndex: 3, FragmentTotal: 3));
    }

    [Fact]
    public void ConstructorRejectsZeroFragmentTotal()
    {
        Assert.Throws<ArgumentOutOfRangeException>(
            () => new PacketHeader(1, 1, 1, PacketFlags.None, FragmentIndex: 0, FragmentTotal: 0));
    }

    static PacketHeader MakeHeader(PacketFlags flags, int fragmentIndex, int fragmentTotal)
    {
        return new PacketHeader(
            StreamId: 1,
            Sequence: 1,
            PresentationTimestampMicroseconds: 1,
            Flags: flags,
            FragmentIndex: fragmentIndex,
            FragmentTotal: fragmentTotal);
    }
}
