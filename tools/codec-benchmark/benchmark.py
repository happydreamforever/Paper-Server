#!/usr/bin/env python3
"""Replay one SCPR view without mixing peers or directions. No packet contents in reports."""
from __future__ import annotations
import argparse
import collections
import hashlib
import io
import json
import lzma
import math
import platform
from pathlib import Path
import statistics
import struct
import sys
import time

MAX_FILE = 128 * 1024 * 1024
MAX_RECORD = 2 * 1024 * 1024 + 3 * 65537 + 24


def exact(stream, length):
    data = stream.read(length)
    if len(data) != length:
        raise ValueError('truncated recording')
    return data


def mutf(stream):
    size, = struct.unpack('>H', exact(stream, 2))
    # Java writeUTF uses modified UTF-8: NUL is C0 80 and supplementary
    # characters are encoded as two UTF-16 surrogates.
    value = exact(stream, size).replace(b'\xc0\x80', b'\0').decode('utf-8', 'surrogatepass')
    return value.encode('utf-16', 'surrogatepass').decode('utf-16')


def load(path, allow_dropped=False):
    if path.stat().st_size > MAX_FILE:
        raise ValueError('recording exceeds 128 MiB reader limit')
    footer = Path(str(path) + '.txt')
    if not footer.is_file():
        raise ValueError(f'{path.name}: missing completion report')
    fields = dict(line.split('=', 1) for line in footer.read_text().splitlines())
    if fields.get('format') != '1':
        raise ValueError('unknown completion report version')
    dropped = int(fields['dropped_records'])
    if dropped < 0 or (dropped and not allow_dropped):
        raise ValueError(f'{path.name}: dropped {dropped} recording records (use --allow-dropped only for subset analysis)')
    rows = []
    last = -1
    with path.open('rb') as stream:
        if exact(stream, 8) != b'SCPR\0\0\0\1':
            raise ValueError('unknown SCPR header/version')
        accepted = 0
        while prefix := stream.read(4):
            if len(prefix) != 4:
                raise ValueError('truncated record length')
            length, = struct.unpack('>I', prefix)
            if length < 18 or length > MAX_RECORD:
                raise ValueError('invalid record length')
            record = io.BytesIO(exact(stream, length))
            ns, = struct.unpack('>q', exact(record, 8))
            view, direction, kind = (mutf(record) for _ in range(3))
            size, = struct.unpack('>I', exact(record, 4))
            if size > 2 * 1024 * 1024:
                raise ValueError('body exceeds writer limit')
            body = exact(record, size)
            if record.read(1) or ns < 0 or ns < last or direction not in ('s2c', 'c2s'):
                raise ValueError('invalid record framing/timestamp/direction')
            rows.append((ns, view, direction, kind, body))
            last = ns
            accepted += length + 4
    if accepted != int(fields['accepted_bytes']) or accepted + 8 != path.stat().st_size:
        raise ValueError('completion byte count mismatch')
    return rows, dropped


def varint_size(size):
    return max(1, (size.bit_length() + 6) // 7)


class Codec:
    def __init__(self, name):
        self.name = name
        self.encoder = self.decoder = None
        if name.startswith('zstd-'):
            import zstandard as z
            self.z = z
            params = z.ZstdCompressionParameters.from_level(
                int(name.split('-')[1]), window_log=21, write_content_size=0,
                write_checksum=0, format=z.FORMAT_ZSTD1_MAGICLESS)
            self.encoder = z.ZstdCompressor(compression_params=params).compressobj()
            self.decoder = z.ZstdDecompressor(format=z.FORMAT_ZSTD1_MAGICLESS).decompressobj()
        elif name.startswith('brotli-'):
            import brotli
            self.encoder = brotli.Compressor(quality=int(name.split('-')[1]), lgwin=21)
            self.decoder = brotli.Decompressor()
        elif name != 'lzma-6-independent':
            raise ValueError(f'unknown codec {name}')

    def compress(self, body):
        if self.name.startswith('zstd-'):
            return self.encoder.compress(body) + self.encoder.flush(self.z.COMPRESSOBJ_FLUSH_BLOCK)
        if self.name.startswith('brotli-'):
            return self.encoder.process(body) + self.encoder.flush()
        # LZMA has no equivalent sync flush: finish a frame for each batch.
        return lzma.compress(body, preset=6)

    def decompress(self, encoded, expected_size):
        if self.name.startswith('zstd-'):
            return self.decoder.decompress(encoded)
        if self.name.startswith('brotli-'):
            # Brotli's Python binding may retain decoded output even when
            # can_accept_more_data() is true. Drain until this batch is complete.
            output = self.decoder.process(encoded, output_buffer_limit=expected_size + 1)
            while len(output) < expected_size:
                tail = self.decoder.process(b'', output_buffer_limit=expected_size + 1 - len(output))
                if not tail:
                    break
                output += tail
            return output
        return lzma.decompress(encoded)


def replay(bodies, name):
    codec = Codec(name)
    encoded_bytes = compress_ns = decompress_ns = 0
    compression_samples = []
    decompression_samples = []
    for body in bodies:
        if len(body) < 32:
            encoded_bytes += 1 + len(body)  # Same ordinary NEB bypass threshold.
            continue
        start = time.perf_counter_ns()
        encoded = codec.compress(body)
        elapsed = time.perf_counter_ns() - start
        compress_ns += elapsed
        compression_samples.append(elapsed)
        start = time.perf_counter_ns()
        decoded = codec.decompress(encoded, len(body))
        elapsed = time.perf_counter_ns() - start
        decompress_ns += elapsed
        decompression_samples.append(elapsed)
        if decoded != body:
            raise ValueError(f'{name}: batch failed immediate lossless roundtrip')
        encoded_bytes += 1 + varint_size(len(body)) + len(encoded)
    # Do not finish streams: deployed NEB flushes each batch and closes the
    # context at disconnect without sending a footer. Brotli follows that rule.
    def p95(samples):
        return sorted(samples)[math.ceil(len(samples) * .95) - 1] / 1e6 if samples else 0
    return dict(aggregate_payload_bytes=encoded_bytes,
                compress_ms=compress_ns / 1e6, decompress_ms=decompress_ns / 1e6,
                compress_batch_p95_ms=p95(compression_samples),
                compress_batch_max_ms=max(compression_samples, default=0) / 1e6,
                decompress_batch_p95_ms=p95(decompression_samples),
                decompress_batch_max_ms=max(decompression_samples, default=0) / 1e6)


def benchmark(rows, codecs, repeats):
    bodies = [row[4] for row in rows]
    result = []
    for name in codecs:
        replay(bodies, name)  # Untimed warmup, including lossless validation.
        runs = [replay(bodies, name) for _ in range(repeats)]
        sizes = {r['aggregate_payload_bytes'] for r in runs}
        if len(sizes) != 1:
            raise ValueError('nondeterministic compressed size')
        result.append(dict(codec=name, aggregate_payload_bytes=sizes.pop(), exact_roundtrip=True,
                           **{key: statistics.median(r[key] for r in runs) for key in runs[0]
                              if key != 'aggregate_payload_bytes'}))
    baseline = result[0]['aggregate_payload_bytes']
    for item in result:
        item['reduction_vs_zstd3_pct'] = 100 * (baseline - item['aggregate_payload_bytes']) / baseline
    return result


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('files', type=Path, nargs='+', help='SCPR files from ONE peer only')
    parser.add_argument('--view', default='aggregate_raw')
    parser.add_argument('--allow-dropped', action='store_true')
    parser.add_argument('--inspect-only', action='store_true')
    parser.add_argument('--codecs', default='zstd-3,zstd-6,zstd-9,brotli-4,brotli-6,brotli-9,brotli-11,lzma-6-independent')
    parser.add_argument('--repeats', type=int, default=3)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args(argv)
    if not 1 <= args.repeats <= 20:
        parser.error('--repeats must be between 1 and 20')
    codecs = args.codecs.split(',')
    if codecs[0] != 'zstd-3':
        parser.error('first codec must be zstd-3 for the comparison baseline')
    if not args.inspect_only and args.view != 'aggregate_raw':
        parser.error('codec replay currently supports aggregate_raw only; original packets are inspection data')
    report = dict(schema=1, view=args.view, platform=platform.platform(), python=sys.version,
                  repeats=args.repeats, files=[], groups=[],
                  measurement='Aggregate payload: boolean + optional raw-size VarInt + compressed/raw body. No cache credit, outer wrapper, TCP/IP, JVM/JNI or Android timing.')
    if not args.inspect_only:
        import zstandard, brotli
        report['versions'] = dict(zstandard=zstandard.__version__, zstd=zstandard.ZSTD_VERSION, brotli=brotli.__version__)
    for path in args.files:
        rows, dropped = load(path, args.allow_dropped)
        inventory = collections.defaultdict(lambda: dict(records=0, raw_bytes=0))
        for _, view, direction, _, body in rows:
            item = inventory[f'{view}/{direction}']
            item['records'] += 1
            item['raw_bytes'] += len(body)
        report['files'].append(dict(file=path.name, sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
                                    dropped_records=dropped, inventory=dict(inventory)))
        for direction in ('s2c', 'c2s'):
            selected = [r for r in rows if r[1] == args.view and r[2] == direction]
            if not selected:
                continue
            kinds = collections.Counter()
            for row in selected:
                kinds[row[3]] += len(row[4])
            group = dict(file=path.name, direction=direction, records=len(selected),
                         first_ns=selected[0][0], last_ns=selected[-1][0],
                         raw_bytes=sum(len(r[4]) for r in selected),
                         raw_sha256=hashlib.sha256(b''.join(r[4] for r in selected)).hexdigest(),
                         type_bytes=dict(kinds.most_common()))
            if not args.inspect_only:
                group['results'] = benchmark(selected, codecs, args.repeats)
            report['groups'].append(group)
    if not report['groups']:
        parser.error(f'no records for view {args.view!r}')
    output = json.dumps(report, indent=2) + '\n'
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(output)
    else:
        print(output, end='')
    return report


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError, KeyError, ImportError) as exc:
        sys.exit(str(exc))
