/**
 * The file view's own Upload, in the background: a large file goes on with
 * the app closed, as "Upload in the background" does.
 *
 * The explorer asks its host before it uploads (`config.startUpload`, filex
 * after 0.74.1; an older one never asks and uploads in the page). ⚠ It wants
 * the answer at once: true, and the phone's own picker opens. It never asks
 * for an encrypted folder, whose files only the page can encrypt.
 *
 * Files that are in the page already (dropped on it) stay the explorer's:
 * the phone cannot read them again once the page is gone.
 */
export interface UploadAsked {
  /** `<storage>://<folder>`: the folder that was open when the person asked. */
  path: string;
  /** Null: nothing is picked yet. */
  files: unknown[] | null;
}

/** `done`: the explorer reads the folder again and expects no more of us. */
export interface UploadReport {
  done(): void;
}

/** The code the phone's side refuses with, null when it took what was picked (or nothing was). */
export type PickForFolder = (path: string) => Promise<string | null>;

export function startUploadWith(able: () => boolean, pick: PickForFolder): (upload: UploadAsked, report: UploadReport) => boolean {
  // The server says a folder is encrypted and the explorer did not know: the
  // next Upload there is the explorer's, which is what the person is told.
  const theirs = new Set<string>();
  return (upload, report) => {
    if (upload.files || theirs.has(upload.path) || !able()) return false;
    void pick(upload.path)
      .then((refused) => { if (refused === 'encrypted') theirs.add(upload.path); })
      .catch(() => undefined)
      // Where the uploads are is in the app's own status line (uploadState), for every account together.
      .finally(() => report.done());
    return true;
  };
}
