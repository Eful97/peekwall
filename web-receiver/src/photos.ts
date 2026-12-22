/**
 * Browser end of the "photos" data channel (docs/SIGNALING_PROTOCOL.md §6.12): shows the
 * phone's photos over the video, following its zoom. Arrow keys ask for another photo.
 */

/** Same limit as the TV app. */
export const MAX_PHOTO_BYTES = 24 * 1024 * 1024;

/** Joins the binary chunks of one photo; a new header drops an unfinished one. */
export class PhotoInbox {
  private chunks: ArrayBuffer[] = [];
  private missing = 0;

  begin(size: unknown): boolean {
    this.chunks = [];
    const valid = Number.isInteger(size) && (size as number) > 0 && (size as number) <= MAX_PHOTO_BYTES;
    this.missing = valid ? (size as number) : 0;
    return valid;
  }

  /** Returns every chunk once the last one is in, otherwise null. */
  append(chunk: ArrayBuffer): ArrayBuffer[] | null {
    if (this.missing === 0) return null;
    this.missing -= chunk.byteLength;
    if (this.missing < 0) {
      this.begin(0);
      return null;
    }
    this.chunks.push(chunk);
    if (this.missing > 0) return null;
    const photo = this.chunks;
    this.chunks = [];
    return photo;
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

  function onMessage(event: MessageEvent<string | ArrayBuffer>): void {
    if (typeof event.data !== 'string') {
      const photo = inbox.append(event.data);
      if (!photo) return;
      URL.revokeObjectURL(url);
      url = URL.createObjectURL(new Blob(photo, { type: 'image/jpeg' }));
      view = { scale: 1, x: 0.5, y: 0.5 };
      image.src = url;
      image.hidden = false;
      return;
    }
    const message = JSON.parse(event.data) as Record<string, unknown>;
    if (message.type === 'photo') inbox.begin(message.size);
    else if (message.type === 'hide') hide();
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
        opened.send(JSON.stringify({ type: 'ready' }));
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
