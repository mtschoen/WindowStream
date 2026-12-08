namespace WindowStream.Core.Transport;

public sealed class NalReassembler
{
    readonly IClock _clock;
    readonly TimeSpan _reassemblyTimeout;
    readonly Dictionary<(uint StreamId, uint Sequence), FragmentBuffer> _buffers = new();
    readonly object _synchronizationMonitor = new();

    public NalReassembler(IClock clock, TimeSpan reassemblyTimeout)
    {
        ArgumentNullException.ThrowIfNull(clock);
        if (reassemblyTimeout < TimeSpan.Zero)
        {
            throw new ArgumentOutOfRangeException(nameof(reassemblyTimeout), reassemblyTimeout, "timeout must be non-negative");
        }
        _clock = clock;
        _reassemblyTimeout = reassemblyTimeout;
    }

    public ReassembledNalUnit? Offer(PacketHeader header, byte[] payload)
    {
        lock (_synchronizationMonitor)
        {
            ArgumentNullException.ThrowIfNull(payload);
            if (payload.Length > PacketHeader.MaximumPayloadByteLength)
            {
                throw new ArgumentException(
                    $"payload {payload.Length} bytes exceeds maximum {PacketHeader.MaximumPayloadByteLength}",
                    nameof(payload));
            }

            var key = (header.StreamId, header.Sequence);
            var now = _clock.UtcNow;
            if (!_buffers.TryGetValue(key, out var buffer))
            {
                buffer = new FragmentBuffer(
                    header.FragmentTotal,
                    header.IsIdrFrame,
                    header.PresentationTimestampMicroseconds,
                    now);
                _buffers[key] = buffer;
            }
            else if (buffer.FragmentTotal != header.FragmentTotal
                || buffer.PresentationTimestampMicroseconds != header.PresentationTimestampMicroseconds
                || buffer.IsIdrFrame != header.IsIdrFrame
                || now - buffer.FirstSeenAt > _reassemblyTimeout)
            {
                return null;
            }

            if (!buffer.AddFragment(header.FragmentIndex, payload) || !buffer.IsComplete)
            {
                return null;
            }

            _buffers.Remove(key);
            return new ReassembledNalUnit(
                StreamId: header.StreamId,
                Sequence: header.Sequence,
                PresentationTimestampMicroseconds: buffer.PresentationTimestampMicroseconds,
                IsIdrFrame: buffer.IsIdrFrame,
                NalUnit: buffer.Concatenate());
        }
    }

    public int PurgeExpired()
    {
        lock (_synchronizationMonitor)
        {
            var now = _clock.UtcNow;
            List<(uint StreamId, uint Sequence)> expiredKeys = new();
            foreach (var entry in _buffers)
            {
                if (now - entry.Value.FirstSeenAt > _reassemblyTimeout)
                {
                    expiredKeys.Add(entry.Key);
                }
            }
            foreach (var expiredKey in expiredKeys)
            {
                _buffers.Remove(expiredKey);
            }
            return expiredKeys.Count;
        }
    }

    sealed class FragmentBuffer
    {
        readonly Dictionary<int, byte[]> _fragments = new();

        public FragmentBuffer(int fragmentTotal, bool isIdrFrame, ulong presentationTimestampMicroseconds, DateTimeOffset firstSeenAt)
        {
            FragmentTotal = fragmentTotal;
            IsIdrFrame = isIdrFrame;
            PresentationTimestampMicroseconds = presentationTimestampMicroseconds;
            FirstSeenAt = firstSeenAt;
        }

        public int FragmentTotal { get; }
        public bool IsIdrFrame { get; }
        public ulong PresentationTimestampMicroseconds { get; }
        public DateTimeOffset FirstSeenAt { get; }
        public bool IsComplete => _fragments.Count == FragmentTotal;

        public bool AddFragment(int index, byte[] payload)
        {
            return _fragments.TryAdd(index, payload);
        }

        public byte[] Concatenate()
        {
            var totalLength = 0;
            for (var i = 0; i < FragmentTotal; i++)
            {
                totalLength += _fragments[i].Length;
            }

            var result = new byte[totalLength];
            var cursor = 0;
            for (var i = 0; i < FragmentTotal; i++)
            {
                var fragment = _fragments[i];
                Array.Copy(fragment, 0, result, cursor, fragment.Length);
                cursor += fragment.Length;
            }
            return result;
        }
    }
}

