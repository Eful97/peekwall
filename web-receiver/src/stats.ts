/**
 * WebRTC statistics extraction for the receiver overlay.
 *
 * Pure helpers (no DOM) so bitrate math and report parsing can be unit tested in
 * Node. The UI samples `getStats()` once per second (acceptance criterion 4).
 */

export type StatsReportLike = Iterable<[string, Record<string, unknown>]>;

export interface StatsSnapshot {
  width?: number;
  height?: number;
  fps?: number;
  bitrateKbps?: number;
  rttMs?: number;
  packetsLost?: number;
  jitterMs?: number;
  codec?: string;
}

export interface BitrateState {
  bytes: number;
  at: number;
}

export interface StatsSample {
  snapshot: StatsSnapshot;
  previous: BitrateState | null;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null;
}

function numberField(record: Record<string, unknown>, key: string): number | undefined {
  const value = record[key];
  return typeof value === 'number' && Number.isFinite(value) ? value : undefined;
}

function stringField(record: Record<string, unknown>, key: string): string | undefined {
  const value = record[key];
  return typeof value === 'string' ? value : undefined;
}

/**
 * Parse an `RTCStatsReport` into the fields the overlay needs.
 *
 * Selects the inbound video RTP stream, the selected (or first succeeded)
 * candidate pair for RTT, and the codec mime type.
 */
export function readStats(report: StatsReportLike): StatsSnapshot {
  const entries = new Map<string, Record<string, unknown>>();
  for (const [id, entry] of report) {
    if (isRecord(entry)) entries.set(id, entry);
  }

  let video: Record<string, unknown> | undefined;
  for (const entry of entries.values()) {
    if (entry.type !== 'inbound-rtp') continue;
    const kind = stringField(entry, 'kind') ?? stringField(entry, 'mediaType');
    if (kind === 'video') {
      video = entry;
      break;
    }
  }

  const snapshot: StatsSnapshot = {};
  if (video) {
    const width = numberField(video, 'frameWidth');
    const height = numberField(video, 'frameHeight');
    const fps = numberField(video, 'framesPerSecond');
    const packetsLost = numberField(video, 'packetsLost');
    const jitter = numberField(video, 'jitter');
    if (width !== undefined) snapshot.width = width;
    if (height !== undefined) snapshot.height = height;
    if (fps !== undefined) snapshot.fps = Math.round(fps * 10) / 10;
    if (packetsLost !== undefined) snapshot.packetsLost = packetsLost;
    if (jitter !== undefined) snapshot.jitterMs = Math.round(jitter * 1000);
    const codecId = stringField(video, 'codecId');
    if (codecId !== undefined) {
      const codec = entries.get(codecId);
      const mimeType = codec ? stringField(codec, 'mimeType') : undefined;
      if (mimeType !== undefined) snapshot.codec = mimeType.replace(/^video\//i, '');
    }
  }

  let selectedPair: Record<string, unknown> | undefined;
  for (const entry of entries.values()) {
    if (entry.type !== 'transport') continue;
    const selectedId = stringField(entry, 'selectedCandidatePairId');
    if (selectedId !== undefined) selectedPair = entries.get(selectedId);
    if (selectedPair) break;
  }
  if (!selectedPair) {
    for (const entry of entries.values()) {
      if (entry.type !== 'candidate-pair') continue;
      if (entry.state === 'succeeded' && entry.nominated === true) {
        selectedPair = entry;
        break;
      }
    }
  }
  if (!selectedPair) {
    for (const entry of entries.values()) {
      if (entry.type === 'candidate-pair' && entry.state === 'succeeded') {
        selectedPair = entry;
        break;
      }
    }
  }
  if (selectedPair) {
    const rtt = numberField(selectedPair, 'currentRoundTripTime');
    if (rtt !== undefined) snapshot.rttMs = Math.round(rtt * 1000 * 10) / 10;
  }

  return snapshot;
}

/**
 * Compute receive bitrate in kbps from byte counters.
 * `(bytes * 8) / milliseconds` is numerically kbit/s.
 */
export function computeBitrateKbps(
  previousBytes: number | undefined,
  currentBytes: number | undefined,
  elapsedMs: number,
): number | undefined {
  if (previousBytes === undefined || currentBytes === undefined) return undefined;
  if (!Number.isFinite(previousBytes) || !Number.isFinite(currentBytes)) return undefined;
  if (!Number.isFinite(elapsedMs) || elapsedMs <= 0) return undefined;
  if (previousBytes < 0 || currentBytes < previousBytes) return undefined;
  const kbps = ((currentBytes - previousBytes) * 8) / elapsedMs;
  return Math.round(kbps * 10) / 10;
}

export interface StatsProvider {
  getStats(): Promise<StatsReportLike>;
}

/**
 * Run one sample: read the report, compute bitrate against the previous sample,
 * and return the new state to pass into the next call.
 */
export async function sampleStats(
  provider: StatsProvider,
  previous: BitrateState | null,
  now: number,
): Promise<StatsSample> {
  const report = await provider.getStats();
  const entries: Array<[string, Record<string, unknown>]> = [];
  for (const [id, entry] of report) {
    if (isRecord(entry)) entries.push([id, entry]);
  }
  const snapshot = readStats(entries);

  let bytes: number | undefined;
  for (const [, entry] of entries) {
    if (entry.type === 'inbound-rtp' && (entry.kind === 'video' || entry.mediaType === 'video')) {
      bytes = numberField(entry, 'bytesReceived');
      break;
    }
  }

  if (bytes !== undefined) {
    if (previous !== null) {
      const bitrate = computeBitrateKbps(previous.bytes, bytes, now - previous.at);
      if (bitrate !== undefined) snapshot.bitrateKbps = bitrate;
    }
    return { snapshot, previous: { bytes, at: now } };
  }

  return { snapshot, previous };
}
