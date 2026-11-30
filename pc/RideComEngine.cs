using System.Buffers.Binary;
using System.Diagnostics;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using Concentus.Enums;
using Concentus.Structs;
using NAudio.Wave;

namespace RideComPC;

public static class RideComProtocol
{
    public const byte Magic0 = 0x52; // 'R'
    public const byte Magic1 = 0x43; // 'C'
    public const byte Version = 1;
    public const int HeaderSize = 12;
    public const int DefaultPort = 50000;

    public const int SampleRate = 16000;
    public const int Channels = 1;
    public const int FrameMs = 20;
    public const int FrameSamples = 320; // 16000 * 20 / 1000
    public const int FrameBytes = FrameSamples * 2;

    public const byte FlagVoiceActive = 1 << 0;
    public const byte FlagPttActive = 1 << 1;
    public const byte FlagFecPresent = 1 << 2;
    public const byte FlagTalkspurtEnd = 1 << 3;
    public const byte FlagMultiFrame = 1 << 4;

    public static (byte[] WirePayload, bool HasRedundant) PackDualFrame(byte[] currentOpus, byte[]? prevOpus)
    {
        if (prevOpus == null || prevOpus.Length == 0 || currentOpus.Length + prevOpus.Length + 2 > 1200)
        {
            return (currentOpus, false);
        }
        var buf = new byte[2 + currentOpus.Length + prevOpus.Length];
        BinaryPrimitives.WriteUInt16BigEndian(buf.AsSpan(0, 2), (ushort)currentOpus.Length);
        Buffer.BlockCopy(currentOpus, 0, buf, 2, currentOpus.Length);
        Buffer.BlockCopy(prevOpus, 0, buf, 2 + currentOpus.Length, prevOpus.Length);
        return (buf, true);
    }

    public static (byte[] Primary, byte[]? RedundantPrev) UnpackDualFrame(byte[] payload, byte flags)
    {
        if ((flags & FlagFecPresent) != 0 && payload.Length >= 4)
        {
            int currLen = BinaryPrimitives.ReadUInt16BigEndian(payload.AsSpan(0, 2));
            if (currLen >= 1 && currLen <= payload.Length - 2)
            {
                var curr = new byte[currLen];
                Buffer.BlockCopy(payload, 2, curr, 0, currLen);
                byte[]? prev = null;
                int prevLen = payload.Length - 2 - currLen;
                if (prevLen > 0)
                {
                    prev = new byte[prevLen];
                    Buffer.BlockCopy(payload, 2 + currLen, prev, 0, prevLen);
                }
                return (curr, prev);
            }
        }
        return (payload, null);
    }

    public static List<byte[]> UnpackFrames(byte[] payload, byte flags)
    {
        if ((flags & FlagMultiFrame) != 0 && payload.Length >= 4)
        {
            int count = payload[0];
            if (count >= 1 && count <= 8)
            {
                var outFrames = new List<byte[]>(count);
                int offset = 1;
                bool ok = true;
                for (int i = 0; i < count; i++)
                {
                    if (offset + 2 > payload.Length)
                    {
                        ok = false;
                        break;
                    }
                    int len = BinaryPrimitives.ReadUInt16BigEndian(payload.AsSpan(offset, 2));
                    offset += 2;
                    if (len < 1 || offset + len > payload.Length)
                    {
                        ok = false;
                        break;
                    }
                    var slice = new byte[len];
                    Buffer.BlockCopy(payload, offset, slice, 0, len);
                    outFrames.Add(slice);
                    offset += len;
                }
                if (ok && outFrames.Count > 0) return outFrames;
            }
        }

        if ((flags & FlagFecPresent) != 0)
        {
            var (curr, prev) = UnpackDualFrame(payload, flags);
            var list = new List<byte[]>(2);
            if (curr.Length > 0) list.Add(curr);
            if (prev != null && prev.Length > 0) list.Add(prev);
            return list;
        }

        return payload.Length > 0 ? new List<byte[]>(1) { payload } : new List<byte[]>(0);
    }
}

public enum PacketType : byte
{
    Audio = 0x1,
    Hello = 0x2,
    HelloAck = 0x3,
    Ping = 0x4,
    Pong = 0x5,
    Bye = 0x6,
    Music = 0x7
}

public sealed record RideComStatus(
    bool Active,
    bool PeerConnected,
    string PeerName,
    string PeerIp,
    int RttMs,
    float PacketLossPct,
    float InputLevelDb,
    bool VoxOpen,
    int BufferDepthMs,
    bool RemoteMusicActive
);

/// <summary>
/// Sequence-ordered jitter buffer with configurable pre-buffer, gentle 1-frame catch-up,
/// dual-packet redundancy deduplication, and 120ms talkspurt re-sync.
/// </summary>
internal sealed class PcJitterBuffer
{
    private const int Capacity = 64;
    private const int MusicTargetFrames = 12;
    private readonly (int Seq, byte[] Payload, byte Flags)?[] _slots = new (int, byte[], byte)?[Capacity];
    private readonly object _lock = new();
    private readonly bool _isMusicStream;

    private int _targetFrames;
    private bool _initialized;
    private bool _buffering = true;
    private int _nextReadSeq;
    private int _highestSeenSeq;
    private int _consecutiveMissing;
    private int _pendingLost;
    private int _bufferingWaitPops;

    public long TotalExpected { get; private set; }
    public long TotalLost { get; private set; }

    public PcJitterBuffer(bool isMusicStream = false)
    {
        _isMusicStream = isMusicStream;
        _targetFrames = isMusicStream ? MusicTargetFrames : 3;
    }

    public void SetTargetFrames(int frames)
    {
        lock (_lock)
        {
            if (_isMusicStream)
            {
                _targetFrames = MusicTargetFrames;
                return;
            }
            _targetFrames = Math.Clamp(frames, 1, 8);
        }
    }

    public void Reset()
    {
        lock (_lock)
        {
            RearmUnlocked();
            TotalExpected = 0;
            TotalLost = 0;
        }
    }

    public int CurrentDepthMs()
    {
        lock (_lock)
        {
            if (!_initialized) return 0;
            int d = Math.Max(0, SeqDiff(_highestSeenSeq, _nextReadSeq) + 1);
            return d * RideComProtocol.FrameMs;
        }
    }

    public float PacketLossPercent()
    {
        lock (_lock)
        {
            return TotalExpected > 0 ? (TotalLost * 100f / TotalExpected) : 0f;
        }
    }

    public void Push(ushort seq, byte[] payload, byte flags = RideComProtocol.FlagVoiceActive)
    {
        lock (_lock)
        {
            int normSeq = seq & 0xFFFF;
            if (!_initialized)
            {
                _initialized = true;
                _buffering = true;
                _nextReadSeq = normSeq;
                _highestSeenSeq = normSeq;
                _consecutiveMissing = 0;
                _pendingLost = 0;
                _bufferingWaitPops = 0;
            }
            else
            {
                var existing = _slots[normSeq % Capacity];
                if (existing.HasValue && existing.Value.Seq == normSeq)
                {
                    return;
                }
                int diff = SeqDiff(normSeq, _nextReadSeq);
                int resyncLimit = _isMusicStream ? 52 : 40;
                if (diff < -resyncLimit || diff > resyncLimit)
                {
                    Array.Clear(_slots);
                    _nextReadSeq = normSeq;
                    _highestSeenSeq = normSeq;
                    _buffering = true;
                    _consecutiveMissing = 0;
                    _pendingLost = 0;
                    _bufferingWaitPops = 0;
                }
                else if (diff < 0)
                {
                    return;
                }
                else if (_pendingLost > 0)
                {
                    CommitPendingLossUnlocked();
                }

                if (SeqDiff(normSeq, _highestSeenSeq) > 0)
                {
                    _highestSeenSeq = normSeq;
                }
            }
            _slots[normSeq % Capacity] = (normSeq, payload, flags);
        }
    }

    /// <summary>
    /// Returns: 1 = got frame, 2 = FEC recovery from next frame, 0 = missing (use PLC), -1 = buffering/idle (silence).
    /// </summary>
    public int Pop(out byte[]? payload)
    {
        lock (_lock)
        {
            payload = null;
            if (!_initialized) return -1;

            int depth = SeqDiff(_highestSeenSeq, _nextReadSeq) + 1;
            if (_buffering)
            {
                if (depth >= _targetFrames || HasTalkspurtEndQueuedUnlocked(depth))
                {
                    _buffering = false;
                    _consecutiveMissing = 0;
                    _pendingLost = 0;
                    _bufferingWaitPops = 0;
                }
                else
                {
                    _bufferingWaitPops++;
                    int maxWaitPops = _isMusicStream ? 36 : 10;
                    if (_bufferingWaitPops >= maxWaitPops)
                    {
                        RearmUnlocked();
                    }
                    return -1;
                }
            }

            int maxDepth = _isMusicStream ? 28 : (_targetFrames + 6);
            if (depth > maxDepth)
            {
                _slots[_nextReadSeq % Capacity] = null;
                _nextReadSeq = (_nextReadSeq + 1) & 0xFFFF;
            }

            int idx = _nextReadSeq % Capacity;
            var slot = _slots[idx];
            if (slot.HasValue && slot.Value.Seq == _nextReadSeq)
            {
                _slots[idx] = null;
                _nextReadSeq = (_nextReadSeq + 1) & 0xFFFF;
                if (_pendingLost > 0)
                {
                    CommitPendingLossUnlocked();
                }
                _consecutiveMissing = 0;
                TotalExpected++;
                payload = slot.Value.Payload;
                bool isEnd = (slot.Value.Flags & RideComProtocol.FlagTalkspurtEnd) != 0;
                if (isEnd && SeqDiff(_highestSeenSeq, _nextReadSeq) < 0)
                {
                    RearmUnlocked();
                }
                return 1;
            }

            bool newerQueued = SeqDiff(_highestSeenSeq, _nextReadSeq) > 0;
            _consecutiveMissing++;
            if (!newerQueued)
            {
                int rearmLimit = _isMusicStream ? 25 : 11;
                if (_consecutiveMissing >= rearmLimit)
                {
                    RearmUnlocked();
                    return -1;
                }
                _pendingLost++;
                _nextReadSeq = (_nextReadSeq + 1) & 0xFFFF;
                return 0;
            }

            if (_pendingLost > 0)
            {
                CommitPendingLossUnlocked();
            }
            TotalExpected++;
            TotalLost++;
            int peekSeq = (_nextReadSeq + 1) & 0xFFFF;
            var nextSlot = _slots[peekSeq % Capacity];
            _nextReadSeq = peekSeq;
            if (!_isMusicStream && nextSlot.HasValue && nextSlot.Value.Seq == peekSeq)
            {
                payload = nextSlot.Value.Payload;
                return 2;
            }
            return 0;
        }
    }

    private void CommitPendingLossUnlocked()
    {
        TotalExpected += _pendingLost;
        TotalLost += _pendingLost;
        _pendingLost = 0;
    }

    private bool HasTalkspurtEndQueuedUnlocked(int depth)
    {
        if (depth <= 0) return false;
        int scan = Math.Min(depth, Capacity);
        for (int i = 0; i < scan; i++)
        {
            int sSeq = (_nextReadSeq + i) & 0xFFFF;
            var s = _slots[sSeq % Capacity];
            if (s.HasValue && s.Value.Seq == sSeq && (s.Value.Flags & RideComProtocol.FlagTalkspurtEnd) != 0)
            {
                return true;
            }
        }
        return false;
    }

    private void RearmUnlocked()
    {
        Array.Clear(_slots);
        _initialized = false;
        _buffering = true;
        _nextReadSeq = 0;
        _highestSeenSeq = 0;
        _consecutiveMissing = 0;
        _pendingLost = 0;
        _bufferingWaitPops = 0;
    }

    private static int SeqDiff(int a, int b)
    {
        int d = (a & 0xFFFF) - (b & 0xFFFF);
        if (d > 32768) d -= 65536;
        if (d < -32768) d += 65536;
        return d;
    }
}

/// <summary>
/// Dual-Stream Hardware-clock pull-driven IWaveProvider.
/// Decodes both Voice (PacketType.Audio) and shared Music (PacketType.Music) on separate decoders
/// with smooth Auto Voice Ducking.
/// </summary>
internal sealed class JitterWaveProvider : IWaveProvider
{
    private readonly PcJitterBuffer _voiceBuffer;
    private readonly PcJitterBuffer _musicBuffer;
    private readonly OpusDecoder _voiceDecoder;
    private readonly OpusDecoder _musicDecoder;
    private readonly object _decodeLock;
    private readonly Func<bool>? _isLocalVoiceOpen;
    private readonly short[] _voiceScratch = new short[RideComProtocol.FrameSamples];
    private readonly short[] _musicScratch = new short[RideComProtocol.FrameSamples];
    private readonly byte[] _frameBytes = new byte[RideComProtocol.FrameBytes];
    private int _frameOffset = RideComProtocol.FrameBytes;
    private int _consecutiveVoicePlc;
    private int _consecutiveMusicPlc;
    private bool _wasPlayingVoice;
    private float _musicDuckGain = 1.0f;

    public WaveFormat WaveFormat { get; } = new(RideComProtocol.SampleRate, 16, RideComProtocol.Channels);
    public volatile float Volume = 0.75f;

    public JitterWaveProvider(
        PcJitterBuffer voiceBuffer,
        PcJitterBuffer musicBuffer,
        OpusDecoder voiceDecoder,
        OpusDecoder musicDecoder,
        object decodeLock,
        Func<bool>? isLocalVoiceOpen = null)
    {
        _voiceBuffer = voiceBuffer;
        _musicBuffer = musicBuffer;
        _voiceDecoder = voiceDecoder;
        _musicDecoder = musicDecoder;
        _decodeLock = decodeLock;
        _isLocalVoiceOpen = isLocalVoiceOpen;
    }

    public int Read(byte[] buffer, int offset, int count)
    {
        int written = 0;
        while (written < count)
        {
            if (_frameOffset >= RideComProtocol.FrameBytes)
            {
                FillNextFrame();
                _frameOffset = 0;
            }

            int avail = RideComProtocol.FrameBytes - _frameOffset;
            int toCopy = Math.Min(avail, count - written);
            Buffer.BlockCopy(_frameBytes, _frameOffset, buffer, offset + written, toCopy);
            _frameOffset += toCopy;
            written += toCopy;
        }
        return written;
    }

    private void FillNextFrame()
    {
        bool hasVoice = DecodeStream(_voiceBuffer, _voiceDecoder, _voiceScratch, ref _consecutiveVoicePlc, ref _wasPlayingVoice, maxPlcFrames: 4);
        bool dummyWasMusic = true;
        bool hasMusic = DecodeStream(_musicBuffer, _musicDecoder, _musicScratch, ref _consecutiveMusicPlc, ref dummyWasMusic, maxPlcFrames: 6);

        if (!hasVoice)
        {
            Array.Clear(_voiceScratch, 0, _voiceScratch.Length);
        }
        else
        {
            for (int i = 0; i < RideComProtocol.FrameSamples; i++)
            {
                int s = _voiceScratch[i];
                int absS = Math.Abs(s);
                if (absS > 18000)
                {
                    int sign = s >= 0 ? 1 : -1;
                    double excess = (absS - 18000) / 4900.0;
                    int soft = 18000 + (int)(4900.0 * Math.Tanh(excess));
                    _voiceScratch[i] = (short)Math.Clamp(sign * soft, -22900, 22900);
                }
            }
        }

        if (hasMusic)
        {
            bool localVoice = _isLocalVoiceOpen?.Invoke() == true;
            float targetDuck = (hasVoice || localVoice) ? 0.38f : 1.0f;
            float alpha = targetDuck < _musicDuckGain ? 0.35f : 0.06f;
            _musicDuckGain += (targetDuck - _musicDuckGain) * alpha;

            for (int i = 0; i < RideComProtocol.FrameSamples; i++)
            {
                int m = (int)(_musicScratch[i] * _musicDuckGain);
                int sum = _voiceScratch[i] + m;
                if (sum > 29000) sum = 29000 + ((sum - 29000) / 4);
                else if (sum < -29000) sum = -29000 + ((sum + 29000) / 4);
                _voiceScratch[i] = (short)Math.Clamp(sum, short.MinValue, short.MaxValue);
            }
        }

        if (hasVoice || hasMusic)
        {
            float vol = Volume;
            if (vol < 0.99f)
            {
                for (int i = 0; i < RideComProtocol.FrameSamples; i++)
                {
                    _voiceScratch[i] = (short)Math.Clamp(_voiceScratch[i] * vol, short.MinValue, short.MaxValue);
                }
            }
            Buffer.BlockCopy(_voiceScratch, 0, _frameBytes, 0, RideComProtocol.FrameBytes);
        }
        else
        {
            Array.Clear(_frameBytes, 0, _frameBytes.Length);
        }
    }

    private bool DecodeStream(PcJitterBuffer jb, OpusDecoder dec, short[] outPcm, ref int consecutivePlc, ref bool wasPlaying, int maxPlcFrames)
    {
        int status = jb.Pop(out var opus);
        bool hasAudio = false;

        if (status == 1 && opus != null)
        {
            consecutivePlc = 0;
            int decoded;
            lock (_decodeLock)
            {
                decoded = dec.Decode(opus, 0, opus.Length, outPcm, 0, RideComProtocol.FrameSamples, false);
            }
            if (decoded > 0)
            {
                hasAudio = true;
                if (!wasPlaying) ApplyFade(outPcm, fadeIn: true);
            }
        }
        else if (status == 2 && opus != null)
        {
            consecutivePlc = 0;
            int decoded;
            lock (_decodeLock)
            {
                decoded = dec.Decode(opus, 0, opus.Length, outPcm, 0, RideComProtocol.FrameSamples, true);
            }
            if (decoded > 0)
            {
                hasAudio = true;
                if (!wasPlaying) ApplyFade(outPcm, fadeIn: true);
            }
        }
        else if (status == 0 && consecutivePlc < maxPlcFrames)
        {
            consecutivePlc++;
            int decoded;
            lock (_decodeLock)
            {
                decoded = dec.Decode((byte[]?)null, 0, 0, outPcm, 0, RideComProtocol.FrameSamples, false);
            }
            if (decoded > 0)
            {
                hasAudio = true;
                if (maxPlcFrames > 4 && consecutivePlc >= 4)
                {
                    float taper = consecutivePlc switch
                    {
                        4 => 0.78f,
                        5 => 0.52f,
                        _ => 0.26f
                    };
                    for (int i = 0; i < outPcm.Length; i++)
                    {
                        outPcm[i] = (short)(outPcm[i] * taper);
                    }
                    if (consecutivePlc >= maxPlcFrames) ApplyFade(outPcm, fadeIn: false);
                }
                else if (maxPlcFrames <= 4)
                {
                    if (consecutivePlc == 3)
                    {
                        for (int i = 0; i < outPcm.Length; i++)
                        {
                            outPcm[i] = (short)(outPcm[i] * 0.80f);
                        }
                    }
                    else if (consecutivePlc >= 4)
                    {
                        for (int i = 0; i < outPcm.Length; i++)
                        {
                            outPcm[i] = (short)(outPcm[i] * 0.55f);
                        }
                        ApplyFade(outPcm, fadeIn: false);
                    }
                }
            }
        }

        wasPlaying = hasAudio;
        return hasAudio;
    }

    private static void ApplyFade(short[] pcm, bool fadeIn)
    {
        const int ramp = 32;
        for (int i = 0; i < ramp && i < pcm.Length; i++)
        {
            float gain = fadeIn ? (i / (float)ramp) : (1f - i / (float)ramp);
            int idx = fadeIn ? i : (pcm.Length - ramp + i);
            pcm[idx] = (short)(pcm[idx] * gain);
        }
    }
}

public sealed class RideComEngine : IDisposable
{
    private readonly ushort _senderId = (ushort)Random.Shared.Next(1, 65535);
    private readonly Stopwatch _clock = Stopwatch.StartNew();
    private readonly object _encodeLock = new();
    private readonly object _decodeLock = new();
    private readonly object _peerLock = new();

    private readonly OpusEncoder _encoder;
    private readonly OpusDecoder _voiceDecoder;
    private readonly OpusDecoder _musicDecoder;
    private readonly PcJitterBuffer _voiceBuffer = new();
    private readonly PcJitterBuffer _musicBuffer = new(isMusicStream: true);
    private JitterWaveProvider? _waveProvider;

    private UdpClient? _udp;
    private WaveInEvent? _waveIn;
    private WaveOutEvent? _waveOut;
    private CancellationTokenSource? _cts;

    private IPEndPoint? _peerEndpoint;
    private IPAddress? _pinnedPeerIp;
    private ushort? _lockedSenderId;
    private volatile string _peerName = "";
    private long _lastPeerRxMs;
    private long _lastMusicRxMs;
    private volatile int _rttMs;
    private int _txSeq;
    private byte[]? _prevVoiceOpus;

    private readonly List<byte> _captureAccum = new(RideComProtocol.FrameBytes * 4);
    private readonly byte[] _opusScratch = new byte[1276];
    private readonly short[] _silenceFrame = new short[RideComProtocol.FrameSamples];

    private long _lastVoxOpenMs;
    private int _voxOnsetFrames;
    private bool _voxCurrentlyOpen;
    private readonly short[][] _preRoll = { new short[RideComProtocol.FrameSamples], new short[RideComProtocol.FrameSamples], new short[RideComProtocol.FrameSamples] };
    private int _preRollCount;
    private int _preRollWrite;
    private double _hpB0, _hpB1, _hpB2, _hpA1, _hpA2;
    private double _lpB0, _lpB1, _lpB2, _lpA1, _lpA2;
    private double _hpZ1, _hpZ2, _lpZ1, _lpZ2;
    private volatile float _lastInputDb = -90f;
    private volatile bool _lastVoxOpen;
    private bool _wasTransmitting;

    public volatile bool Active;
    public volatile bool Muted;
    public volatile float VoxThresholdDb = -46f;
    public string LocalName { get; set; } = Environment.MachineName;

    public event Action<RideComStatus>? StatusUpdated;

    public RideComEngine()
    {
        _encoder = OpusEncoder.Create(RideComProtocol.SampleRate, RideComProtocol.Channels, OpusApplication.OPUS_APPLICATION_VOIP);
        _encoder.Bitrate = 24000;
        _encoder.Complexity = 5;
        _encoder.SignalType = OpusSignal.OPUS_SIGNAL_VOICE;
        _encoder.UseInbandFEC = true;
        _encoder.PacketLossPercent = 20;

        _voiceDecoder = OpusDecoder.Create(RideComProtocol.SampleRate, RideComProtocol.Channels);
        _musicDecoder = OpusDecoder.Create(RideComProtocol.SampleRate, RideComProtocol.Channels);

        const double q = 0.7071067811865476;
        double w0Hp = 2.0 * Math.PI * 200.0 / RideComProtocol.SampleRate;
        double cosHp = Math.Cos(w0Hp);
        double alphaHp = Math.Sin(w0Hp) / (2.0 * q);
        double a0Hp = 1.0 + alphaHp;
        _hpB0 = ((1.0 + cosHp) * 0.5) / a0Hp;
        _hpB1 = (-(1.0 + cosHp)) / a0Hp;
        _hpB2 = ((1.0 + cosHp) * 0.5) / a0Hp;
        _hpA1 = (-2.0 * cosHp) / a0Hp;
        _hpA2 = (1.0 - alphaHp) / a0Hp;

        double w0Lp = 2.0 * Math.PI * 4600.0 / RideComProtocol.SampleRate;
        double cosLp = Math.Cos(w0Lp);
        double alphaLp = Math.Sin(w0Lp) / (2.0 * q);
        double a0Lp = 1.0 + alphaLp;
        _lpB0 = ((1.0 - cosLp) * 0.5) / a0Lp;
        _lpB1 = (1.0 - cosLp) / a0Lp;
        _lpB2 = ((1.0 - cosLp) * 0.5) / a0Lp;
        _lpA1 = (-2.0 * cosLp) / a0Lp;
        _lpA2 = (1.0 - alphaLp) / a0Lp;
    }

    public void SetBufferFrames(int frames) => _voiceBuffer.SetTargetFrames(frames);

    public void SetOutputVolume(float volume)
    {
        if (_waveProvider != null)
        {
            _waveProvider.Volume = Math.Clamp(volume, 0f, 1f);
        }
    }

    public void Start(string? targetIp, int inputDeviceIndex, int outputDeviceIndex, int bufferFrames = 3, float outputVolume = 0.75f)
    {
        if (Active) return;

        _cts = new CancellationTokenSource();
        _voiceBuffer.Reset();
        _voiceBuffer.SetTargetFrames(bufferFrames);
        _musicBuffer.Reset();
        _lastPeerRxMs = 0;
        _lastMusicRxMs = 0;
        _rttMs = 0;
        _peerName = "";
        _prevVoiceOpus = null;
        _captureAccum.Clear();
        _preRollCount = 0;
        _preRollWrite = 0;

        lock (_peerLock)
        {
            _lockedSenderId = null;
            if (!string.IsNullOrWhiteSpace(targetIp) && IPAddress.TryParse(targetIp.Trim(), out var ip))
            {
                _pinnedPeerIp = ip;
                _peerEndpoint = new IPEndPoint(ip, RideComProtocol.DefaultPort);
            }
            else
            {
                _pinnedPeerIp = null;
                _peerEndpoint = null;
            }
        }

        try
        {
            _udp = new UdpClient();
            _udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            _udp.EnableBroadcast = true;
            _udp.Client.Bind(new IPEndPoint(IPAddress.Any, RideComProtocol.DefaultPort));

            var waveFormat = new WaveFormat(RideComProtocol.SampleRate, 16, RideComProtocol.Channels);
            if (outputDeviceIndex >= 0 && outputDeviceIndex < WaveOut.DeviceCount)
            {
                _waveProvider = new JitterWaveProvider(_voiceBuffer, _musicBuffer, _voiceDecoder, _musicDecoder, _decodeLock, () => _lastVoxOpen)
                {
                    Volume = Math.Clamp(outputVolume, 0f, 1f)
                };

                _waveOut = new WaveOutEvent
                {
                    DeviceNumber = outputDeviceIndex,
                    DesiredLatency = 60,
                    NumberOfBuffers = 3
                };
                _waveOut.Init(_waveProvider);
                _waveOut.Play();
            }

            if (inputDeviceIndex >= 0 && inputDeviceIndex < WaveInEvent.DeviceCount)
            {
                _waveIn = new WaveInEvent
                {
                    DeviceNumber = inputDeviceIndex,
                    WaveFormat = waveFormat,
                    BufferMilliseconds = RideComProtocol.FrameMs
                };
                _waveIn.DataAvailable += OnMicData;
                _waveIn.StartRecording();
            }

            Active = true;

            var token = _cts.Token;
            Task.Run(() => ReceiveLoop(token), token);
            Task.Run(() => KeepAliveLoop(token), token);
            EmitStatus();
        }
        catch
        {
            CleanupResources();
            throw;
        }
    }

    public void SendTestTone(int durationMs = 1200)
    {
        if (!Active) return;
        Task.Run(async () =>
        {
            int frames = Math.Max(1, durationMs / RideComProtocol.FrameMs);
            var pcm = new short[RideComProtocol.FrameSamples];
            int sampleIdx = 0;
            long nextTick = _clock.ElapsedMilliseconds;
            for (int f = 0; f < frames && Active; f++)
            {
                for (int i = 0; i < RideComProtocol.FrameSamples; i++)
                {
                    pcm[i] = (short)(Math.Sin(2.0 * Math.PI * 440.0 * sampleIdx / RideComProtocol.SampleRate) * 10000.0);
                    sampleIdx++;
                }
                int encodedLen;
                lock (_encodeLock)
                {
                    encodedLen = _encoder.Encode(pcm, 0, RideComProtocol.FrameSamples, _opusScratch, 0, _opusScratch.Length);
                }
                if (encodedLen > 0)
                {
                    var payload = new byte[encodedLen];
                    Buffer.BlockCopy(_opusScratch, 0, payload, 0, encodedLen);
                    byte flags = RideComProtocol.FlagVoiceActive;
                    if (f == frames - 1)
                    {
                        flags |= RideComProtocol.FlagTalkspurtEnd;
                    }
                    SendAudioWithRedundancy(flags, payload);
                }
                nextTick += RideComProtocol.FrameMs;
                int wait = (int)(nextTick - _clock.ElapsedMilliseconds);
                if (wait > 0) await Task.Delay(wait);
            }
        });
    }

    public void Stop()
    {
        if (!Active) return;
        Active = false;

        SendControl(PacketType.Bye, Array.Empty<byte>());
        CleanupResources();
        EmitStatus();
    }

    private void CleanupResources()
    {
        try { _cts?.Cancel(); } catch { }
        try { _waveIn?.StopRecording(); } catch { }
        try { _waveIn?.Dispose(); } catch { }
        try { _waveOut?.Stop(); } catch { }
        try { _waveOut?.Dispose(); } catch { }
        try { _udp?.Close(); } catch { }
        try { _udp?.Dispose(); } catch { }

        _waveIn = null;
        _waveOut = null;
        _waveProvider = null;
        _udp = null;
        _prevVoiceOpus = null;
        _cts?.Dispose();
        _cts = null;
        _lastInputDb = -90f;
        _lastVoxOpen = false;
    }

    private ushort NextTxSeq() => (ushort)(Interlocked.Increment(ref _txSeq) - 1);

    private void SendAudioWithRedundancy(byte flags, byte[] opusPayload)
    {
        bool isEnd = (flags & RideComProtocol.FlagTalkspurtEnd) != 0;
        var (wirePayload, hasRedundant) = RideComProtocol.PackDualFrame(opusPayload, _prevVoiceOpus);
        _prevVoiceOpus = isEnd ? null : opusPayload;
        byte finalFlags = hasRedundant ? (byte)(flags | RideComProtocol.FlagFecPresent) : flags;
        SendPacket(PacketType.Audio, finalFlags, NextTxSeq(), wirePayload);
    }

    private void OnMicData(object? sender, WaveInEventArgs e)
    {
        if (!Active || e.BytesRecorded <= 0) return;

        for (int i = 0; i < e.BytesRecorded; i++)
        {
            _captureAccum.Add(e.Buffer[i]);
        }

        while (_captureAccum.Count >= RideComProtocol.FrameBytes)
        {
            var pcm = new short[RideComProtocol.FrameSamples];
            double sumSq = 0;
            // 2nd-order Butterworth 200Hz HPF + 4.6kHz anti-harshness LPF + -3.1 dBFS comfort ceiling
            for (int i = 0; i < RideComProtocol.FrameSamples; i++)
            {
                short rawS = (short)(_captureAccum[i * 2] | (_captureAccum[i * 2 + 1] << 8));
                double x = rawS / 32768.0;

                double hp = _hpB0 * x + _hpZ1;
                _hpZ1 = _hpB1 * x - _hpA1 * hp + _hpZ2;
                _hpZ2 = _hpB2 * x - _hpA2 * hp;

                double y = _lpB0 * hp + _lpZ1;
                _lpZ1 = _lpB1 * hp - _lpA1 * y + _lpZ2;
                _lpZ2 = _lpB2 * hp - _lpA2 * y;

                double absY = Math.Abs(y);
                if (absY > 0.55)
                {
                    double sign = y >= 0 ? 1.0 : -1.0;
                    y = sign * (0.55 + 0.15 * Math.Tanh((absY - 0.55) / 0.15));
                }

                pcm[i] = (short)Math.Clamp((int)Math.Round(y * 32767.0), short.MinValue, short.MaxValue);
                sumSq += y * y;
            }
            _captureAccum.RemoveRange(0, RideComProtocol.FrameBytes);

            double rms = Math.Sqrt(sumSq / RideComProtocol.FrameSamples);
            float db = rms > 1e-6 ? (float)(20.0 * Math.Log10(rms)) : -90f;
            _lastInputDb = db;

            long nowMs = _clock.ElapsedMilliseconds;
            bool gateOpen;
            if (VoxThresholdDb <= -68f)
            {
                _lastVoxOpenMs = nowMs;
                _voxCurrentlyOpen = true;
                _voxOnsetFrames = 3;
                gateOpen = true;
            }
            else if (_voxCurrentlyOpen)
            {
                if (db >= VoxThresholdDb - 2.5f)
                {
                    _lastVoxOpenMs = nowMs;
                    gateOpen = true;
                }
                else if ((nowMs - _lastVoxOpenMs) <= 240)
                {
                    gateOpen = true;
                }
                else
                {
                    _voxCurrentlyOpen = false;
                    _voxOnsetFrames = 0;
                    gateOpen = false;
                }
            }
            else
            {
                if (db >= VoxThresholdDb)
                {
                    _voxOnsetFrames++;
                    if (_voxOnsetFrames >= 3)
                    {
                        _voxCurrentlyOpen = true;
                        _lastVoxOpenMs = nowMs;
                        gateOpen = true;
                    }
                    else
                    {
                        gateOpen = false;
                    }
                }
                else
                {
                    _voxOnsetFrames = 0;
                    gateOpen = false;
                }
            }

            bool shouldTx = !Muted && gateOpen;
            _lastVoxOpen = shouldTx;

            if (shouldTx)
            {
                if (!_wasTransmitting)
                {
                    _wasTransmitting = true;
                    int prCount = _preRollCount;
                    int startSlot = (prCount == 3) ? _preRollWrite : 0;
                    for (int p = 0; p < prCount; p++)
                    {
                        var prFrame = (short[])_preRoll[(startSlot + p) % 3].Clone();
                        if (prCount == 3)
                        {
                            float gStart = p == 0 ? 0.30f : (p == 1 ? 0.60f : 0.90f);
                            float gEnd = p == 0 ? 0.60f : (p == 1 ? 0.90f : 1.00f);
                            float invLen = 1f / prFrame.Length;
                            for (int k = 0; k < prFrame.Length; k++)
                            {
                                float gain = gStart + (gEnd - gStart) * (k * invLen);
                                prFrame[k] = (short)Math.Clamp((int)(prFrame[k] * gain), short.MinValue, short.MaxValue);
                            }
                        }
                        int prLen;
                        lock (_encodeLock)
                        {
                            prLen = _encoder.Encode(prFrame, 0, RideComProtocol.FrameSamples, _opusScratch, 0, _opusScratch.Length);
                        }
                        if (prLen > 0)
                        {
                            var prPayload = new byte[prLen];
                            Buffer.BlockCopy(_opusScratch, 0, prPayload, 0, prLen);
                            SendAudioWithRedundancy(RideComProtocol.FlagVoiceActive, prPayload);
                        }
                    }
                    _preRollCount = 0;
                    _preRollWrite = 0;
                }

                int encodedLen;
                lock (_encodeLock)
                {
                    encodedLen = _encoder.Encode(pcm, 0, RideComProtocol.FrameSamples, _opusScratch, 0, _opusScratch.Length);
                }
                if (encodedLen > 0)
                {
                    var payload = new byte[encodedLen];
                    Buffer.BlockCopy(_opusScratch, 0, payload, 0, encodedLen);
                    SendAudioWithRedundancy(RideComProtocol.FlagVoiceActive, payload);
                }
            }
            else
            {
                if (_wasTransmitting)
                {
                    _wasTransmitting = false;
                    int encodedLen;
                    lock (_encodeLock)
                    {
                        encodedLen = _encoder.Encode(_silenceFrame, 0, RideComProtocol.FrameSamples, _opusScratch, 0, _opusScratch.Length);
                    }
                    if (encodedLen > 0)
                    {
                        var payload = new byte[encodedLen];
                        Buffer.BlockCopy(_opusScratch, 0, payload, 0, encodedLen);
                        SendAudioWithRedundancy(RideComProtocol.FlagTalkspurtEnd, payload);
                    }
                }
                Buffer.BlockCopy(pcm, 0, _preRoll[_preRollWrite], 0, RideComProtocol.FrameBytes);
                _preRollWrite = (_preRollWrite + 1) % 3;
                if (_preRollCount < 3) _preRollCount++;
            }
        }
    }

    private static void PushUnpacked(PcJitterBuffer jb, ushort seq, byte flags, byte[] rawPayload)
    {
        var frames = RideComProtocol.UnpackFrames(rawPayload, flags);
        for (int i = frames.Count - 1; i >= 0; i--)
        {
            byte[] frame = frames[i];
            if (frame.Length == 0) continue;
            ushort frameSeq = (ushort)((seq - i) & 0xFFFF);
            byte frameFlags = i > 0 ? (byte)(flags & ~RideComProtocol.FlagTalkspurtEnd) : flags;
            jb.Push(frameSeq, frame, frameFlags);
        }
    }

    private void ReceiveLoop(CancellationToken token)
    {
        var remote = new IPEndPoint(IPAddress.Any, 0);
        while (!token.IsCancellationRequested && _udp != null)
        {
            try
            {
                byte[] data = _udp.Receive(ref remote);
                if (data.Length < RideComProtocol.HeaderSize) continue;
                if (data[0] != RideComProtocol.Magic0 || data[1] != RideComProtocol.Magic1) continue;

                byte verType = data[2];
                if ((verType >> 4) != RideComProtocol.Version) continue;
                var type = (PacketType)(verType & 0x0F);
                byte flags = data[3];

                ushort seq = BinaryPrimitives.ReadUInt16BigEndian(data.AsSpan(4, 2));
                ushort senderId = BinaryPrimitives.ReadUInt16BigEndian(data.AsSpan(6, 2));
                if (senderId == _senderId) continue;

                long nowMs = _clock.ElapsedMilliseconds;
                bool accepted;
                lock (_peerLock)
                {
                    bool alive = _lockedSenderId.HasValue && _lastPeerRxMs > 0 && (nowMs - _lastPeerRxMs) < 8000;
                    if (alive)
                    {
                        if (senderId != _lockedSenderId!.Value)
                        {
                            accepted = false;
                        }
                        else
                        {
                            accepted = true;
                            if (type == PacketType.Bye)
                            {
                                _lockedSenderId = null;
                                _lastPeerRxMs = 0;
                            }
                            else
                            {
                                _lastPeerRxMs = nowMs;
                                if (_peerEndpoint == null || !_peerEndpoint.Address.Equals(remote.Address) || _peerEndpoint.Port != remote.Port)
                                {
                                    _peerEndpoint = new IPEndPoint(remote.Address, remote.Port);
                                }
                            }
                        }
                    }
                    else
                    {
                        if (_pinnedPeerIp != null && !remote.Address.Equals(_pinnedPeerIp))
                        {
                            accepted = false;
                        }
                        else
                        {
                            accepted = true;
                            if (type == PacketType.Bye)
                            {
                                _lockedSenderId = null;
                                _lastPeerRxMs = 0;
                            }
                            else
                            {
                                _lockedSenderId = senderId;
                                _lastPeerRxMs = nowMs;
                                _peerEndpoint = new IPEndPoint(remote.Address, remote.Port);
                            }
                        }
                    }
                }
                if (!accepted) continue;

                int payloadLen = data.Length - RideComProtocol.HeaderSize;
                switch (type)
                {
                    case PacketType.Audio:
                        if (payloadLen > 0)
                        {
                            var opus = new byte[payloadLen];
                            Buffer.BlockCopy(data, RideComProtocol.HeaderSize, opus, 0, payloadLen);
                            PushUnpacked(_voiceBuffer, seq, flags, opus);
                        }
                        break;
                    case PacketType.Music:
                        if (payloadLen > 0)
                        {
                            _lastMusicRxMs = _clock.ElapsedMilliseconds;
                            var opus = new byte[payloadLen];
                            Buffer.BlockCopy(data, RideComProtocol.HeaderSize, opus, 0, payloadLen);
                            PushUnpacked(_musicBuffer, seq, flags, opus);
                        }
                        break;
                    case PacketType.Hello:
                        _peerName = payloadLen > 0 ? Encoding.UTF8.GetString(data, RideComProtocol.HeaderSize, payloadLen) : remote.Address.ToString();
                        SendPacketTo(PacketType.HelloAck, 0, 0, Encoding.UTF8.GetBytes(LocalName), new IPEndPoint(remote.Address, remote.Port));
                        EmitStatus();
                        break;
                    case PacketType.HelloAck:
                        _peerName = payloadLen > 0 ? Encoding.UTF8.GetString(data, RideComProtocol.HeaderSize, payloadLen) : remote.Address.ToString();
                        EmitStatus();
                        break;
                    case PacketType.Ping:
                        if (payloadLen > 0)
                        {
                            var echo = new byte[payloadLen];
                            Buffer.BlockCopy(data, RideComProtocol.HeaderSize, echo, 0, payloadLen);
                            SendControl(PacketType.Pong, echo);
                        }
                        break;
                    case PacketType.Pong:
                        if (payloadLen >= 8)
                        {
                            long sent = BinaryPrimitives.ReadInt64BigEndian(data.AsSpan(RideComProtocol.HeaderSize, 8));
                            _rttMs = (int)Math.Clamp(_clock.ElapsedMilliseconds - sent, 0, 9999);
                            EmitStatus();
                        }
                        break;
                    case PacketType.Bye:
                        lock (_peerLock)
                        {
                            _lastPeerRxMs = 0;
                            _rttMs = 0;
                        }
                        EmitStatus();
                        break;
                }
            }
            catch (SocketException)
            {
                if (!Active) break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
        }
    }

    private async Task KeepAliveLoop(CancellationToken token)
    {
        int tick = 0;
        var helloBytes = Encoding.UTF8.GetBytes(LocalName);
        while (!token.IsCancellationRequested && Active)
        {
            if (tick % 4 == 0)
            {
                IPEndPoint? target;
                bool alive;
                lock (_peerLock)
                {
                    target = _peerEndpoint;
                    alive = _lastPeerRxMs > 0 && (_clock.ElapsedMilliseconds - _lastPeerRxMs) < 8000;
                }

                if (!alive)
                {
                    if (target != null)
                    {
                        SendPacketTo(PacketType.Hello, 0, 0, helloBytes, target);
                    }
                    // Zero-Touch Broadcast Auto-Connect only when no explicit IP was pinned
                    if (_pinnedPeerIp == null)
                    {
                        foreach (var bcast in GetSubnetBroadcastEndpoints())
                        {
                            SendPacketTo(PacketType.Hello, 0, 0, helloBytes, bcast);
                        }
                    }
                }
                else if (target != null)
                {
                    var pingPayload = new byte[8];
                    BinaryPrimitives.WriteInt64BigEndian(pingPayload, _clock.ElapsedMilliseconds);
                    SendControl(PacketType.Ping, pingPayload);
                }
            }
            tick++;

            EmitStatus();
            try { await Task.Delay(250, token); } catch { break; }
        }
    }

    private void SendControl(PacketType type, byte[] payload) => SendPacket(type, 0, 0, payload);

    private void SendPacket(PacketType type, byte flags, ushort seq, byte[] payload)
    {
        IPEndPoint? target;
        lock (_peerLock) { target = _peerEndpoint; }
        if (target != null)
        {
            SendPacketTo(type, flags, seq, payload, target);
        }
    }

    private void SendPacketTo(PacketType type, byte flags, ushort seq, byte[] payload, IPEndPoint target)
    {
        var udp = _udp;
        if (udp == null) return;

        var packet = new byte[RideComProtocol.HeaderSize + payload.Length];
        packet[0] = RideComProtocol.Magic0;
        packet[1] = RideComProtocol.Magic1;
        packet[2] = (byte)((RideComProtocol.Version << 4) | ((byte)type & 0x0F));
        packet[3] = flags;
        BinaryPrimitives.WriteUInt16BigEndian(packet.AsSpan(4, 2), seq);
        BinaryPrimitives.WriteUInt16BigEndian(packet.AsSpan(6, 2), _senderId);
        BinaryPrimitives.WriteUInt32BigEndian(packet.AsSpan(8, 4), (uint)_clock.ElapsedMilliseconds);
        if (payload.Length > 0)
        {
            Buffer.BlockCopy(payload, 0, packet, RideComProtocol.HeaderSize, payload.Length);
        }

        try { udp.Send(packet, packet.Length, target); } catch { }
    }

    private static List<IPEndPoint> GetSubnetBroadcastEndpoints()
    {
        var list = new List<IPEndPoint>();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily == AddressFamily.InterNetwork)
                    {
                        var bytes = ua.Address.GetAddressBytes();
                        var maskBytes = ua.IPv4Mask?.GetAddressBytes();
                        if (maskBytes != null && maskBytes.Length == 4)
                        {
                            var subnetBcast = new IPAddress(new byte[]
                            {
                                (byte)(bytes[0] | ~maskBytes[0]),
                                (byte)(bytes[1] | ~maskBytes[1]),
                                (byte)(bytes[2] | ~maskBytes[2]),
                                (byte)(bytes[3] | ~maskBytes[3])
                            });
                            list.Add(new IPEndPoint(subnetBcast, RideComProtocol.DefaultPort));
                        }
                        var bcast = new IPAddress(new byte[] { bytes[0], bytes[1], bytes[2], 255 });
                        list.Add(new IPEndPoint(bcast, RideComProtocol.DefaultPort));
                        if (bytes[3] != 1)
                        {
                            var gw = new IPAddress(new byte[] { bytes[0], bytes[1], bytes[2], 1 });
                            list.Add(new IPEndPoint(gw, RideComProtocol.DefaultPort));
                        }
                    }
                }
            }
        }
        catch { }
        return list;
    }

    private void EmitStatus()
    {
        bool alive;
        bool musicAlive;
        string peerIp;
        long now = _clock.ElapsedMilliseconds;
        lock (_peerLock)
        {
            alive = Active && _lastPeerRxMs > 0 && (now - _lastPeerRxMs) < 8000;
            musicAlive = alive && _lastMusicRxMs > 0 && (now - _lastMusicRxMs) < 750;
            peerIp = _peerEndpoint?.Address.ToString() ?? "";
        }
        StatusUpdated?.Invoke(new RideComStatus(
            Active: Active,
            PeerConnected: alive,
            PeerName: _peerName,
            PeerIp: peerIp,
            RttMs: alive ? _rttMs : 0,
            PacketLossPct: _voiceBuffer.PacketLossPercent(),
            InputLevelDb: _lastInputDb,
            VoxOpen: _lastVoxOpen,
            BufferDepthMs: _voiceBuffer.CurrentDepthMs(),
            RemoteMusicActive: musicAlive
        ));
    }

    public static List<string> GetLocalIpv4Addresses()
    {
        var result = new List<string>();
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up) continue;
            if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
            foreach (var ua in ni.GetIPProperties().UnicastAddresses)
            {
                if (ua.Address.AddressFamily == AddressFamily.InterNetwork)
                {
                    result.Add($"{ua.Address} ({ni.Name})");
                }
            }
        }
        return result;
    }

    public void Dispose() => Stop();
}
