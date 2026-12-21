"""Summarize single-pointer HomeActivity drags in Android Perfetto captures.

Use input + gfx + android.surfaceflinger.frametimeline for pacing or input
+ binder_driver for IPC. Binder counts cover the whole capture, including
replies and any unrelated traffic between the two processes.
"""
import argparse
from collections import defaultdict
from math import ceil
from pathlib import Path

from perfetto.trace_processor import TraceProcessor


def drags(trace):
    start = None
    moves = 0
    for row in trace.query("""
        SELECT ts, name FROM slice
        WHERE name LIKE 'publishMotionEvent%flutterlauncher.home%HomeActivity%'
        ORDER BY ts
    """):
        if 'action=DOWN)' in row.name:
            start, moves = row.ts, 0
        elif 'action=MOVE)' in row.name:
            moves += 1
        elif 'action=UP)' in row.name:
            if start is not None and moves:
                yield start, row.ts, moves
            start = None
        else:
            start = None


def render_threads(trace):
    # Match named Android buffer queues, since release traces may omit
    # thread names. Do not count the final TextureView -> VRI composition.
    for row in trace.query("""
        SELECT p.pid, t.tid, s.name AS surface, count(*) AS frames
        FROM slice s JOIN thread_track tt ON tt.id = s.track_id
        JOIN thread t USING (utid) JOIN process p USING (upid)
        WHERE (p.name LIKE 'dev.flutterlauncher.home:%wallpaper'
               OR p.name = 'dev.flutterlauncher.home:desktop')
          AND (s.name LIKE 'dequeueBuffer - SurfaceTexture-%'
               OR s.name LIKE 'dequeueBuffer - Wallpaper%')
        GROUP BY p.pid, t.tid, s.name ORDER BY p.pid, t.tid, s.name
    """):
        print(f'pid {row.pid} tid {row.tid}  {row.surface}  {row.frames} dequeues')


def load(trace, gaps, startup_ms=0):
    windows = list(drags(trace))
    if not windows:
        raise ValueError('No complete HomeActivity drags. Check input tracing.')
    print(f'{len(windows)} drags, {sum(w[2] for w in windows)} MOVE events')
    # One display frame can present several transactions. Collapse by timestamp.
    screen = list(trace.query("""
        SELECT a.ts AS ts, d.ts + d.dur AS presented
        FROM actual_frame_timeline_slice a
        JOIN actual_frame_timeline_slice d
          ON d.display_frame_token = a.display_frame_token
        WHERE d.layer_name IS NULL AND d.dur > 0
          AND a.layer_name LIKE '%flutterlauncher.home%HomeActivity%'
          AND a.present_type != 'Dropped Frame'
    """))
    wallpaper = list(trace.query("""
        SELECT s.ts AS ts FROM slice s
        JOIN thread_track tt ON tt.id = s.track_id
        JOIN thread t USING (utid) JOIN process p USING (upid)
        WHERE (p.name LIKE 'dev.flutterlauncher.home:%wallpaper'
               OR p.name = 'dev.flutterlauncher.home:desktop')
          AND s.name LIKE 'onFrameAvailable - Wallpaper%'
    """))
    for down, up, _ in windows:
        phases = [('drag', down, up), ('release', up, up + 225000000)]
        if startup_ms:
            # A subset of drag, selected by frame start, not presentation.
            phases.append((f'first {startup_ms} ms', down,
                           min(up, down + startup_ms * 1000000)))
        for phase, start, end in phases:
            tracks = {
                'Home presented': {r.presented for r in screen if start <= r.ts < end},
                'Wallpaper available': {r.ts for r in wallpaper if start <= r.ts < end},
            }
            for label, times in tracks.items():
                ordered = sorted(times)
                if len(ordered) > 1:
                    gaps[phase, label].extend(
                        (b - a) / 1e6 for a, b in zip(ordered, ordered[1:])
                    )
    trace.query('INCLUDE PERFETTO MODULE android.binder;')
    for row in trace.query("""
        SELECT client_process AS src, server_process AS dst, count(*) AS total
        FROM android_binder_txns
        WHERE (client_process = 'dev.flutterlauncher.home:desktop'
               AND server_process LIKE 'dev.flutterlauncher.home:%wallpaper')
           OR (server_process = 'dev.flutterlauncher.home:desktop'
               AND client_process LIKE 'dev.flutterlauncher.home:%wallpaper')
        GROUP BY 1, 2
    """):
        print(f'{row.src} -> {row.dst}  {row.total} Binder transactions')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('traces', type=Path, nargs='+')
    parser.add_argument('--threads', action='store_true',
                        help='Only list SurfaceTexture and wallpaper queue threads')
    parser.add_argument('--startup-ms', type=int, default=0,
                        help='Also summarize frames starting within N ms of DOWN')
    args = parser.parse_args()
    if args.startup_ms < 0:
        parser.error('--startup-ms must be non-negative')
    gaps = defaultdict(list)
    for path in args.traces:
        print(path)
        with TraceProcessor(trace=str(path)) as trace:
            if args.threads:
                render_threads(trace)
            else:
                load(trace, gaps, args.startup_ms)
    for (phase, label), values in gaps.items():
        n = len(values)
        p95 = sorted(values)[ceil(.95 * n) - 1]
        print(f'{phase} {label}  {1000 * n / sum(values):.1f} fps  '
              f'P95 {p95:.2f} ms  >12.5 ms {sum(x > 12.5 for x in values)}/{n}  '
              f'>24 ms {sum(x > 24 for x in values)}/{n}')


if __name__ == '__main__':
    main()
