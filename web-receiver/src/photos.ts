/**
 * Browser end of the "photos" data channel (docs/SIGNALING_PROTOCOL.md §6.12): shows the
 * phone's photos over the video, following its zoom. Arrow keys ask for another photo.
 */

/** Same limit as the TV app. */
export const MAX_PHOTO_BYTES = 24 * 1024 * 1024;

/** The phone counts the same way, so it knows what is still here without asking. */
const MAX_HELD = 4;

export interface ReceivedPhoto {
  chunks: ArrayBuffer[];
  /** Display it now, instead of only holding it. */
  show: boolean;
}

/** Joins the chunks of a photo and holds the last few; a new header drops an unfinished one. */
export class PhotoInbox {
  private chunks: ArrayBuffer[] = [];
  private missing = 0;
  private id: unknown;
  private show = true;
  private readonly photos = new Map<unknown, ArrayBuffer[]>();

  begin(size: unknown, id?: unknown, show = true): boolean {
    this.chunks = [];
    this.id = id;
    this.show = show;
    const valid = Number.isInteger(size) && (size as number) > 0 && (size as number) <= MAX_PHOTO_BYTES;
    this.missing = valid ? (size as number) : 0;
    return valid;
  }

  /** Returns the photo once its last chunk is in, otherwise null. */
  append(chunk: ArrayBuffer): ReceivedPhoto | null {
    if (this.missing === 0) return null;
    this.missing -= chunk.byteLength;
    if (this.missing < 0) {
      this.begin(0);
      return null;
    }
    this.chunks.push(chunk);
    if (this.missing > 0) return null;
    const { chunks, id, show } = this;
    this.chunks = [];
    if (id !== undefined) {
      this.photos.delete(id);
      this.photos.set(id, chunks);
      if (this.photos.size > MAX_HELD) this.photos.delete(this.photos.keys().next().value);
    }
    return { chunks, show };
  }

  held(id: unknown): ArrayBuffer[] | undefined {
    return this.photos.get(id);
  }

  clear(): void {
    this.photos.clear();
    this.begin(0);
  }
}

export interface PhotoViewer {
  open(channel: RTCDataChannel): void;
  close(): void;
}

export function createPhotoViewer(image: HTMLImageElement, onReady: () => void): PhotoViewer {
  const inbox = new PhotoInbox();
  let channel: RTCDataChannel | null = null;
  let url = '';
  let view = { scale: 1, x: 0.5, y: 0.5 };

  function hide(): void {
    inbox.clear();
    image.hidden = true;
    image.removeAttribute('src');
    URL.revokeObjectURL(url);
  }

  function apply(): void {
    const { clientWidth: width, clientHeight: height, naturalWidth, naturalHeight } = image;
    if (!naturalWidth || !width) return;
    const size = Math.min(width / naturalWidth, height / naturalHeight) * view.scale;
    // `half` is half of what is visible: no black edge while there is photo left to show.
    const offset = (value: number, natural: number, visible: number): number => {
      const half = visible / (2 * natural * size);
      const centre = half >= 0.5 ? 0.5 : Math.min(Math.max(value, half), 1 - half);
      return (0.5 - centre) * natural * size;
    };
    const x = offset(view.x, naturalWidth, width);
    const y = offset(view.y, naturalHeight, height);
    image.style.transform = `translate(${x}px, ${y}px) scale(${view.scale})`;
  }

  function show(chunks: ArrayBuffer[]): void {
    URL.revokeObjectURL(url);
    url = URL.createObjectURL(new Blob(chunks, { type: 'image/jpeg' }));
    view = { scale: 1, x: 0.5, y: 0.5 };
    image.src = url;
    image.hidden = false;
  }

  function onMessage(event: MessageEvent<string | ArrayBuffer>): void {
    if (typeof event.data !== 'string') {
      const photo = inbox.append(event.data);
      if (photo?.show) show(photo.chunks);
      return;
    }
    const message = JSON.parse(event.data) as Record<string, unknown>;
    if (message.type === 'photo' || message.type === 'preload') {
      inbox.begin(message.size, message.id, message.type === 'photo');
    } else if (message.type === 'show') {
      const held = inbox.held(message.id);
      if (held) show(held);
    } else if (message.type === 'hide') hide();
    else if (message.type === 'view') {
      const [scale, x, y] = [message.scale, message.x, message.y].map(Number) as [number, number, number];
      if (![scale, x, y].every(Number.isFinite)) return;
      view = { scale: Math.min(Math.max(scale, 1), 8), x, y };
      apply();
    }
  }

  image.addEventListener('load', apply);
  window.addEventListener('resize', apply);
  window.addEventListener('keydown', (event) => {
    if (image.hidden || channel?.readyState !== 'open') return;
    const by = event.key === 'ArrowRight' ? 1 : event.key === 'ArrowLeft' ? -1 : 0;
    if (by !== 0) channel.send(JSON.stringify({ type: 'step', by }));
  });

  return {
    open(opened): void {
      channel = opened;
      opened.binaryType = 'arraybuffer';
      opened.onmessage = onMessage;
      const ready = (): void => {
        opened.send(JSON.stringify({ type: 'ready', preload: true }));
        onReady();
      };
      if (opened.readyState === 'open') ready();
      else opened.onopen = ready;
    },
    close(): void {
      channel = null;
      hide();
    },
  };
}
