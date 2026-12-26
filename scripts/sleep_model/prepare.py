"""Convert the pinned PhysioNet sleep-accel archive to Dayflow's 30 s windows."""
from hashlib import sha256
from pathlib import Path
from zipfile import ZipFile

import numpy as np


WORK = Path(__file__).resolve().parents[2] / 'build' / 'sleep-train'
ARCHIVE = WORK / 'sleep-accel-1.0.0.zip'
DIGEST = 'f0c1345070823a21e2bcc23a0a2f0cd82b85add5fc7797713dd7ab64a224ff8a'
FEATURES = ('accStd', 'accMax', 'hrStd', 'hrDelta', 'motion3', 'motion11',
            'motion31', 'hrMean11', 'hrStd11', 'hrStd31')


def motion_epochs(stream, n):
    # The source accelerometer samples at ~50 Hz. Retain the first sample in
    # each 100 ms bin to match the watch's requested rate, including gaps.
    acc = np.full(n * 300, np.nan)
    while chunk := stream.readlines(4 * 1024 * 1024):
        rows = np.loadtxt(chunk, ndmin=2)
        rows = rows[(rows[:, 0] >= 0) & (rows[:, 0] < n * 30)]
        ticks, first = np.unique((rows[:, 0] * 10).astype(int), return_index=True)
        empty = np.isnan(acc[ticks])
        g = np.linalg.norm(rows[first[empty], 1:4], axis=1)
        acc[ticks[empty]] = np.abs(g - 1.0)
    acc = acc.reshape(n, 300)
    valid = np.isfinite(acc).sum(axis=1) >= 150
    std = np.full(n, np.nan)
    peak = np.full(n, np.nan)
    std[valid] = np.nanstd(acc[valid], axis=1)
    peak[valid] = np.nanmax(acc[valid], axis=1)
    return std, peak


def heart_epochs(stream, n):
    # Some public files contain repeated blocks of exactly the same samples.
    rows = np.unique(np.loadtxt(stream, delimiter=',', ndmin=2), axis=0)
    rows = rows[(rows[:, 0] >= 0) & (rows[:, 1] > 0) & np.isfinite(rows[:, 1])]
    edges = np.searchsorted(rows[:, 0], np.arange(n + 1) * 30)
    mean = np.full(n, np.nan)
    std = np.zeros(n)
    for i, (start, end) in enumerate(zip(edges, edges[1:])):
        if start < end:
            samples = rows[start:end, 1]
            mean[i], std[i] = samples.mean(), samples.std()
        elif end and (i + 1) * 30 - rows[end - 1, 0] <= 90:
            mean[i] = rows[end - 1, 1]
    return mean, std


def features(acc, peak, hr, hr_std):
    valid = np.isfinite(acc) & np.isfinite(peak) & np.isfinite(hr) & (hr > 0)
    result = np.full((len(hr), len(FEATURES)), np.nan, dtype=np.float32)
    if not valid.any():
        return result
    delta = hr - np.median(hr[valid])
    for i in np.flatnonzero(valid):
        def window(values, radius):
            span = slice(max(i - radius, 0), i + radius + 1)
            return values[span][valid[span]]

        result[i] = (acc[i], peak[i], hr_std[i], delta[i],
                     *(window(acc, r).mean() for r in (1, 5, 15)),
                     window(delta, 5).mean(), window(hr, 5).std(), window(hr, 15).std())
    return result


def prepare():
    digest = sha256()
    with ARCHIVE.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(block)
    if digest.hexdigest() != DIGEST:
        raise ValueError(f'Unexpected SHA-256 for {ARCHIVE.name}')
    nights, targets, groups = [], [], []
    with ZipFile(ARCHIVE) as archive:
        root = archive.namelist()[0].split('/')[0]
        label_files = sorted(p for p in archive.namelist() if '/labels/' in p and p.endswith('.txt'))
        for group, path in enumerate(label_files):
            subject = Path(path).name.split('_')[0]
            with archive.open(path) as stream:
                seconds, labels = np.loadtxt(stream, dtype=int).T
            n = len(labels)
            if not np.array_equal(seconds, np.arange(n) * 30):
                raise ValueError('Expected consecutive 30 s PSG epochs')
            with archive.open(f'{root}/motion/{subject}_acceleration.txt') as stream:
                acc, peak = motion_epochs(stream, n)
            with archive.open(f'{root}/heart_rate/{subject}_heartrate.txt') as stream:
                hr, std = heart_epochs(stream, n)
            nights.append(features(acc, peak, hr, std))
            targets.append(labels)
            groups.append(np.full(n, group))
            print(f'Processed {group + 1}/{len(label_files)}', flush=True)
    np.savez(WORK / 'epochs.npz', x=np.vstack(nights), psg=np.concatenate(targets),
             groups=np.concatenate(groups), names=FEATURES)


if __name__ == '__main__':
    prepare()
