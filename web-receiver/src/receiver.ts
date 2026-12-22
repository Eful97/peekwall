/**
 * Receiver-side WebRTC session: answers exactly one sender offer.
 *
 * The sender always creates the offer (docs/ARCHITECTURE.md §1), so the receiver
 * never negotiates glare or renegotiation in v0.1. Host candidates only
 * (`iceServers: []`) is the default LAN path and must still connect.
 */

import { RemoteIceQueue, type IceCandidateInitLike } from './ice-queue.js';
import type { Logger } from './logging.js';
import type { IceCandidatePayload, MediaHint, PeerRef, SdpInit } from './signaling.js';

export interface ReceiverSessionCallbacks {
  onLocalCandidate(candidate: IceCandidatePayload | null): void;
  onAnswer(answer: SdpInit): void;
  onTrack(stream: MediaStream | null, track: MediaStreamTrack): void;
  onPhotoChannel(channel: RTCDataChannel): void;
  onConnectionState(state: RTCPeerConnectionState): void;
  onError(error: Error): void;
}

export interface ReceiverSessionOptions {
  callbacks: ReceiverSessionCallbacks;
  logger?: Logger;
  /** Injectable for tests; defaults to the browser constructor. */
  peerConnectionFactory?: (configuration: RTCConfiguration) => RTCPeerConnection;
}

export class ReceiverSession {
  private readonly callbacks: ReceiverSessionCallbacks;
  private readonly logger?: Logger;
  private readonly factory: (configuration: RTCConfiguration) => RTCPeerConnection;
  private readonly iceQueue: RemoteIceQueue;
  private pc: RTCPeerConnection | null = null;
  private closed = false;
  private remoteStream: MediaStream | null = null;

  constructor(options: ReceiverSessionOptions) {
    this.callbacks = options.callbacks;
    this.logger = options.logger;
    this.factory =
      options.peerConnectionFactory ??
      ((configuration) => new RTCPeerConnection(configuration));
    this.iceQueue = new RemoteIceQueue(
      async (candidate) => {
        const pc = this.pc;
        if (!pc) throw new Error('peer connection is not initialized');
        if (candidate === null) {
          await pc.addIceCandidate(undefined);
          return;
        }
        await pc.addIceCandidate(candidate as RTCIceCandidateInit);
      },
      {
        onError: (error, candidate) => {
          this.report(
            `failed to apply remote ICE candidate${candidate === null ? ' (end-of-candidates)' : ''}`,
            error,
          );
        },
      },
    );
  }

  get remoteMediaStream(): MediaStream | null {
    return this.remoteStream;
  }

  get isClosed(): boolean {
    return this.closed;
  }

  get pendingRemoteCandidates(): number {
    return this.iceQueue.size;
  }

  /**
   * Apply the sender's offer, flush queued ICE, and produce the answer.
   *
   * Throws if the SDP is rejected by the browser; the caller surfaces the error
   * in the UI and closes the session.
   */
  async handleOffer(offer: SdpInit, _from?: PeerRef, _media?: MediaHint): Promise<void> {
    if (this.closed) return;
    if (this.pc) this.closePeerConnection();

    // Unified Plan is the browser default and the only mode v0.1 uses; there is
    // no Plan B fallback and no renegotiation (the sender offers exactly once).
    const pc = this.factory({
      // Host candidates only (docs/ARCHITECTURE.md §2): TURN is out of scope
      // for v0.1, and the LAN path must work with no STUN server at all.
      iceServers: [],
      bundlePolicy: 'max-bundle',
      rtcpMuxPolicy: 'require',
    });
    this.pc = pc;

    pc.onicecandidate = (event): void => {
      if (this.closed) return;
      const candidate = event.candidate;
      if (!candidate) {
        // End-of-candidates (protocol §6.7, conformance item 5).
        this.callbacks.onLocalCandidate(null);
        return;
      }
      this.callbacks.onLocalCandidate({
        candidate: candidate.candidate,
        sdpMid: candidate.sdpMid,
        sdpMLineIndex: candidate.sdpMLineIndex,
        usernameFragment: candidate.usernameFragment ?? null,
      });
    };

    pc.ontrack = (event): void => {
      if (this.closed) return;
      const stream = event.streams[0] ?? null;
      if (stream) this.remoteStream = stream;
      this.callbacks.onTrack(stream, event.track);
    };

    pc.ondatachannel = (event): void => {
      if (!this.closed && event.channel.label === 'photos') this.callbacks.onPhotoChannel(event.channel);
    };

    pc.onconnectionstatechange = (): void => {
      if (this.closed) return;
      this.logger?.info(`peer connection state: ${pc.connectionState}`);
      this.callbacks.onConnectionState(pc.connectionState);
    };

    try {
      await pc.setRemoteDescription({ type: 'offer', sdp: offer.sdp });
      await this.iceQueue.markRemoteDescriptionSet();

      const answer = await pc.createAnswer();
      await pc.setLocalDescription(answer);
      const localSdp = pc.localDescription?.sdp ?? answer.sdp ?? '';
      if (localSdp.length === 0) throw new Error('browser produced an empty answer SDP');

      this.callbacks.onAnswer({ type: 'answer', sdp: localSdp });
    } catch (error) {
      this.report('failed to answer offer', error);
      throw error instanceof Error ? error : new Error(String(error));
    }
  }

  /**
   * Accept a remote ICE candidate, including the `candidate: null` marker.
   * Candidates arriving before the offer are queued instead of dropped.
   */
  addRemoteCandidate(candidate: IceCandidateInitLike | null): void {
    if (this.closed) return;
    this.iceQueue.add(candidate);
  }

  getStats(): Promise<RTCStatsReport> | null {
    return this.pc ? this.pc.getStats() : null;
  }

  close(): void {
    if (this.closed) return;
    this.closed = true;
    this.iceQueue.reset();
    this.closePeerConnection();
    this.remoteStream = null;
  }

  private closePeerConnection(): void {
    const pc = this.pc;
    if (!pc) return;
    this.pc = null;
    pc.onicecandidate = null;
    pc.ontrack = null;
    pc.ondatachannel = null;
    pc.onconnectionstatechange = null;
    try {
      pc.close();
    } catch (error) {
      this.logger?.warn('failed to close peer connection', error);
    }
  }

  private report(message: string, error: unknown): void {
    const normalized = error instanceof Error ? error : new Error(String(error));
    this.logger?.warn(message, normalized);
    this.callbacks.onError(normalized);
  }
}
