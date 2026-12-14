/**
 * Remote ICE candidate queue (protocol §6.7, conformance item 4).
 *
 * The server preserves per-direction order but does not buffer, so a receiver
 * can see `ice` before the offer is applied. Candidates are queued until
 * `setRemoteDescription` resolves, then applied in arrival order, including the
 * end-of-candidates marker (`candidate: null`).
 */

export interface IceCandidateInitLike {
  candidate: string;
  sdpMid?: string | null;
  sdpMLineIndex?: number | null;
  usernameFragment?: string | null;
}

export type QueuedCandidate = IceCandidateInitLike | null;
export type ApplyCandidate = (candidate: QueuedCandidate) => void | Promise<void>;

export interface RemoteIceQueueOptions {
  /** Called when `apply` rejects; the queue continues with later candidates. */
  onError?: (error: unknown, candidate: QueuedCandidate) => void;
}

export class RemoteIceQueue {
  private readonly pending: QueuedCandidate[] = [];
  private readonly apply: ApplyCandidate;
  private readonly onError?: (error: unknown, candidate: QueuedCandidate) => void;
  private chain: Promise<void> = Promise.resolve();
  private remoteReady = false;
  private disposed = false;
  private appliedCount = 0;

  constructor(apply: ApplyCandidate, options: RemoteIceQueueOptions = {}) {
    this.apply = apply;
    this.onError = options.onError;
  }

  /** Number of candidates still waiting for the remote description. */
  get size(): number {
    return this.pending.length;
  }

  /** Number of candidates handed to `apply` so far. */
  get applied(): number {
    return this.appliedCount;
  }

  get isReady(): boolean {
    return this.remoteReady;
  }

  /**
   * Queue or apply one candidate. Returns `true` when accepted, `false` after
   * disposal. The end-of-candidates marker is represented by `null`.
   */
  add(candidate: QueuedCandidate): boolean {
    if (this.disposed) return false;
    if (!this.remoteReady) {
      this.pending.push(candidate);
      return true;
    }
    this.enqueue(candidate);
    return true;
  }

  /**
   * Mark `setRemoteDescription` as resolved and flush queued candidates in
   * order. Resolves once every queued candidate has been applied (errors are
   * reported through `onError`, they do not stall the queue).
   */
  markRemoteDescriptionSet(): Promise<void> {
    if (this.disposed) return Promise.resolve();
    if (!this.remoteReady) {
      this.remoteReady = true;
      const queued = this.pending.splice(0, this.pending.length);
      for (const candidate of queued) this.enqueue(candidate);
    }
    return this.chain;
  }

  /** Drop buffered candidates and stop accepting new ones. */
  reset(): void {
    this.disposed = true;
    this.pending.length = 0;
    this.chain = Promise.resolve();
  }

  private enqueue(candidate: QueuedCandidate): void {
    this.chain = this.chain.then(async () => {
      if (this.disposed) return;
      this.appliedCount += 1;
      try {
        await this.apply(candidate);
      } catch (error) {
        this.onError?.(error, candidate);
      }
    });
  }
}
