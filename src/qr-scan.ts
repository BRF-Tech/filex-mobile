/**
 * The camera reading a QR code, in the app's own page on both platforms.
 *
 * getUserMedia and jsQR (Apache-2.0, plain JavaScript in the bundle): no
 * Google service, no native scanner, and the picture is looked at here, frame
 * by frame, never kept and never sent. (The browser's own BarcodeDetector is
 * Play services on Android and missing on iOS.) Asked for only when the person
 * presses "Scan a code".
 */
import type jsQR from 'jsqr';

export type CameraTrouble = 'denied' | 'none';

export class CameraError extends Error {
  constructor(readonly kind: CameraTrouble) {
    super(kind);
  }
}

/** Longest side of the picture that is searched: enough for a code that fills a third of it. */
const LOOK_AT = 800;
const EVERY_MS = 150;

/** The text of a QR code in a picture, or null. */
export function readCode(decode: typeof jsQR, picture: ImageData): string | null {
  // Dark on light, as filex draws it, in the dark theme too.
  return decode(picture.data, picture.width, picture.height, { inversionAttempts: 'dontInvert' })?.data || null;
}

/**
 * Shows the camera in `video` and gives each text it reads to `found` until
 * that says true, or `signal` ends it. The camera is off when this returns.
 */
export async function scan(video: HTMLVideoElement, found: (text: string) => boolean, signal: AbortSignal): Promise<void> {
  if (!navigator.mediaDevices?.getUserMedia) throw new CameraError('none');
  const [{ default: decode }, stream] = await Promise.all([
    import('jsqr'),
    navigator.mediaDevices
      .getUserMedia({ audio: false, video: { facingMode: { ideal: 'environment' }, width: { ideal: 1280 }, height: { ideal: 720 } } })
      .catch((err: unknown) => {
        const name = (err as Error)?.name;
        throw new CameraError(name === 'NotAllowedError' || name === 'SecurityError' ? 'denied' : 'none');
      }),
  ]);
  try {
    if (signal.aborted) return;
    video.srcObject = stream;
    await video.play().catch(() => undefined);
    const canvas = document.createElement('canvas');
    const pen = canvas.getContext('2d', { willReadFrequently: true });
    if (!pen) throw new CameraError('none');
    while (!signal.aborted) {
      const { videoWidth: w, videoHeight: h } = video;
      if (w && h && video.readyState >= HTMLMediaElement.HAVE_CURRENT_DATA) {
        const scale = Math.min(1, LOOK_AT / Math.max(w, h));
        canvas.width = Math.round(w * scale);
        canvas.height = Math.round(h * scale);
        pen.drawImage(video, 0, 0, canvas.width, canvas.height);
        const text = readCode(decode, pen.getImageData(0, 0, canvas.width, canvas.height));
        if (text && found(text)) return;
      }
      await new Promise((next) => setTimeout(next, EVERY_MS));
    }
  } finally {
    stream.getTracks().forEach((track) => track.stop());
    video.srcObject = null;
  }
}
