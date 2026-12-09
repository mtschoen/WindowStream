# Viewer connection robustness

The viewer's connection policy lives in `viewer/.../viewer/connection/`, is pure Kotlin (no Android, no sockets, no sleeping), and is
unit-tested at 100%. `MainActivity` (and its backward-compatible alias `UnifiedStreamingActivity`) runs the `ConnectionDirective`s the supervisor
returns and feeds results back as `ConnectionEvent`s across both 2D Home Space and 3D spatial presentations.

- **Discovery runs for the whole session, with no timeout.** A server that is not up yet simply turns up later. The drawer's manual `host:port` field
  is the escape hatch meanwhile; the last value entered is persisted in SharedPreferences.
- **Reconnect goes back through mDNS, never through a cached port.** The coordinator's TCP control port is ephemeral (`tcpPort 0`) and changes on
  every server restart, so a cached `host:port` for a discovered server is always stale. Manually entered endpoints are the exception: they pin the
  supervisor and are retried verbatim.
- **A connection loss invalidates every discovered entry, and restarts the mDNS browse.** A force-killed server sends no mDNS goodbye, so NsdManager
  never fires `onServiceLost` and will not re-announce the same instance name to the existing browse. Without both halves of this the viewer dials the
  dead port forever. After a loss,
  entries stay LISTED but are STALE, and only a resolve that happened after the loss may be dialed - so a fresh `DiscoveryResultReceived` is what
  actually triggers the next dial; the backoff timer just keeps the state machine ticking. A connect *failure* does not invalidate anything: that
  resolve is still current, so the same address is retried.
- **Backoff** is 1 s, 2 s, 4 s, 8 s, capped at 10 s, with unlimited attempts while the activity lives.
- **Server preference** holds for 15 s after a drop: only the same TXT-record hostname is accepted, so a restarting server is not abandoned for a
  neighbouring machine. After that window any discovered server will do.
- **Two identifiers per server, deliberately.** The mDNS instance name keys the discovered-server list because that is what NsdManager reports on
  `onServiceLost`; the TXT-record hostname drives reconnect preference because it survives a restart while the instance name can be renamed by mDNS
  conflict resolution. Service loss is debounced ~2 s, since NsdManager flaps lost/found.
- **Connection loss is detected** from the `TRANSPORT_FAILURE` and `HEARTBEAT_TIMEOUT` error codes `MultiStreamControlClient` emits on its `incoming`
  flow. Losing the connection tears the whole session down (its scope, collectors, panels, and decoders) and reconnects.
- **Connection death is LATCHING state, not an event.** `MultiStreamControlConnection.failure` is a `StateFlow` and is the signal to reconnect off.
  The `incoming` flow has `replay = 0`, so an emission with no subscriber is discarded: a server that hangs up right after SERVER_HELLO reports
  before the activity has wired up its observer, and a fire-and-forget event would be lost for good, stranding the viewer Connected to a dead socket
  with Retry ghosted and auto-connect blocked. Keep it state, not an event, and route new death paths (heartbeat timeout included) through the
  reporter so they latch too.
- **Every control-plane write must funnel through `TransportFailureReporter`.** A dead socket throws `SocketException: Broken pipe` out of
  `LengthPrefixFraming.writeFrame`, and the heartbeat runs in a coroutine launched into the activity scope: an uncaught throw there reaches Android's
  default handler and **kills the viewer process**. The reporter emits one `TRANSPORT_FAILURE`, closes the socket, and
  no-ops thereafter, because a dead socket fails the reader, the heartbeat, and every pending send at once. Writes rethrow after reporting, so
  callers of `send` get a clean failure. If you add a new control-plane write, it needs the same treatment.
- **A clean server shutdown is EOF, not an exception.** `readFrame` returns null and the reader loop exits normally, so that path reports the loss
  explicitly. Deliberate closes arrive as `CancellationException` instead, which is rethrown rather than reported.
- **The server's ERROR carries no windowId**, so a refused OPEN_STREAM is correlated by request order: the coordinator answers requests in order, and
  the reader retires each request from an explicit FIFO as it routes the answer. (The id IS interpolated into the human-readable message, but parsing
  prose is not a correlation strategy.) Picking "some registered mailbox" instead handed window N's refusal to window 1, which consumed it as its own
  answer and left window N parked forever - reachable any time several windows are opened at once, as reconnect does.
- **Every dial needs a connect timeout.** `Socket(InetAddress, port)` blocks for as long as the OS keeps retrying the SYN, and Windows Firewall drops
  packets to a closed port silently rather than refusing them - so a dial at a dead port hung forever with no failure, no backoff, and no next attempt.
  `TimeoutAwareSocketFactory` uses `connect(SocketAddress, timeout)` with a 5 s default instead. Hostname resolution happens in the
  `InetSocketAddress` constructor and is NOT covered by that timeout (irrelevant for the IP literals mDNS supplies).
- **Windows are reopened by native handle**, not by window id: a restarted coordinator assigns fresh ids. Windows that no longer exist are skipped
  and counted in the `WindowsReopened` event.
- **The active viewer connection owns every stream it opens.** When that control connection ends, `CoordinatorControlServer` stops all of its active
  workers with `StreamStoppedReason.ViewerDisconnected` before releasing the one-viewer slot. A reconnect opens replacement streams by native
  window handle, so workers never survive for adoption by a later connection.
- **Diagnostics:** `ConnectionLost`, `ReconnectScheduled`, `Reconnected`, and `WindowsReopened` flow through the `Diagnostics` facade like every other
  `PipelineEvent`, so they land in the in-app event log, the state board, and the JSONL file log.
