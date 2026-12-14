const MAX_SCALE = 6;

/** Wheel / pinch zoom and drag-to-pan for a `object-fit: contain` video inside its frame. */
export function attachZoom(frame: HTMLElement, video: HTMLVideoElement, resetButton: HTMLButtonElement): void {
  let scale = 1;
  let x = 0;
  let y = 0;
  const pointers = new Map<number, { x: number; y: number }>();

  function apply(): void {
    // Clamp to the picture, not the frame: a portrait phone has side bars.
    const { clientWidth: width, clientHeight: height } = frame;
    const fit = Math.min(width / (video.videoWidth || width), height / (video.videoHeight || height));
    const maxX = Math.max(0, ((video.videoWidth || width) * fit * scale - width) / 2);
    const maxY = Math.max(0, ((video.videoHeight || height) * fit * scale - height) / 2);
    x = Math.min(maxX, Math.max(-maxX, x));
    y = Math.min(maxY, Math.max(-maxY, y));
    video.style.transform = scale === 1 ? '' : `translate(${x}px, ${y}px) scale(${scale})`;
    frame.classList.toggle('zoomed', scale > 1);
    resetButton.hidden = scale === 1;
  }

  /** Zoom keeping the point under (clientX, clientY) still. */
  function zoomAt(factor: number, clientX?: number, clientY?: number): void {
    const box = frame.getBoundingClientRect();
    const px = clientX === undefined ? 0 : clientX - box.left - box.width / 2;
    const py = clientY === undefined ? 0 : clientY - box.top - box.height / 2;
    const next = Math.min(MAX_SCALE, Math.max(1, scale * factor));
    x = px - ((px - x) * next) / scale;
    y = py - ((py - y) * next) / scale;
    scale = next;
    apply();
  }

  function reset(): void {
    scale = 1;
    x = 0;
    y = 0;
    apply();
  }

  frame.addEventListener(
    'wheel',
    (event) => {
      event.preventDefault();
      zoomAt(Math.exp(-event.deltaY * 0.0015), event.clientX, event.clientY);
    },
    { passive: false },
  );
  frame.addEventListener('pointerdown', (event) => {
    frame.setPointerCapture(event.pointerId);
    pointers.set(event.pointerId, { x: event.clientX, y: event.clientY });
  });
  frame.addEventListener('pointermove', (event) => {
    const last = pointers.get(event.pointerId);
    if (!last) return;
    const other = [...pointers].find(([id]) => id !== event.pointerId)?.[1];
    if (other) {
      const before = Math.hypot(last.x - other.x, last.y - other.y);
      const after = Math.hypot(event.clientX - other.x, event.clientY - other.y);
      if (before > 0) zoomAt(after / before, (event.clientX + other.x) / 2, (event.clientY + other.y) / 2);
    } else {
      x += event.clientX - last.x;
      y += event.clientY - last.y;
      apply();
    }
    pointers.set(event.pointerId, { x: event.clientX, y: event.clientY });
  });
  for (const type of ['pointerup', 'pointercancel'] as const) {
    frame.addEventListener(type, (event) => pointers.delete(event.pointerId));
  }

  window.addEventListener('keydown', (event) => {
    if (frame.offsetParent === null && document.fullscreenElement !== frame) return;
    if (event.target instanceof HTMLInputElement) return;
    if (event.key === '+') zoomAt(1.25);
    else if (event.key === '-') zoomAt(0.8);
    else if (event.key === '0' || event.key === 'Escape') reset();
  });

  resetButton.addEventListener('click', reset);
  // Reset when the phone rotates, not when WebRTC merely adapts the resolution.
  let portrait = false;
  video.addEventListener('resize', () => {
    const now = video.videoHeight > video.videoWidth;
    if (now !== portrait) reset();
    else apply();
    portrait = now;
  });
  video.addEventListener('emptied', reset);
  window.addEventListener('resize', apply);
  document.addEventListener('fullscreenchange', apply);
}
