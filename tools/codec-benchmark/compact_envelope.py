"""Model only the negotiated identifier change; keep every payload byte unchanged."""
import argparse
import hashlib
import json
from pathlib import Path

from benchmark import load, varint_size
from inspect_families import varint

LEGACY = b'neb:packet_aggregation_packet'
COMPACT = b'neb:a'


def encode_varint(value):
    result = bytearray()
    while value >= 128:
        result.append((value & 127) | 128)
        value >>= 7
    result.append(value)
    return bytes(result)


def rewrite(frame):
    _, offset = varint(frame, 0)  # Preserve the live protocol's packet ID.
    id_end = offset
    size, offset = varint(frame, offset)
    if frame[offset:offset + size] != LEGACY:
        return None
    if offset + size >= len(frame):
        raise ValueError('aggregate missing payload')
    return frame[:id_end] + encode_varint(len(COMPACT)) + COMPACT + frame[offset + size:]


def uncompressed_frame_size(frame):
    # Compression enabled, aggregate bypasses outer zlib: zero raw-length VarInt
    # then packet bytes, preceded by the Minecraft frame length.
    length = len(frame) + 1
    return varint_size(length) + length


def model(rows, threshold=128):
    totals = {d: dict(aggregates=0, identifier_bytes_avoided=0, framed_bytes_avoided=0)
              for d in ('s2c', 'c2s')}
    for _, view, direction, _, body in rows:
        if view != 'ordinary_frame_with_id':
            continue
        try:
            changed = rewrite(body)
        except ValueError:
            continue  # Other protocol states may not have a payload identifier.
        if changed is None:
            continue
        # S2C NEB bypasses outer zlib explicitly. C2S normally uses the vanilla
        # path; reject inputs needing unknown live zlib settings instead of
        # silently inventing compressed outer lengths.
        if direction == 'c2s' and threshold >= 0 and len(body) >= threshold:
            raise ValueError('C2S aggregate would use outer zlib; exact wire model needs actual compressor settings')
        item = totals[direction]
        item['aggregates'] += 1
        item['identifier_bytes_avoided'] += len(body) - len(changed)
        if threshold < 0:
            item['framed_bytes_avoided'] += (varint_size(len(body)) + len(body)
                                           - varint_size(len(changed)) - len(changed))
        else:
            item['framed_bytes_avoided'] += uncompressed_frame_size(body) - uncompressed_frame_size(changed)
    return totals


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('files', nargs='+', type=Path, help='complete client recordings only')
    parser.add_argument('--threshold', type=int, default=128)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    report = dict(measurement='Counterfactual framed bytes, not observed deployment savings. '
                              'Payload, batch timing and packet counts unchanged; excludes TCP/IP.',
                  threshold_assumption=args.threshold, files=[])
    for path in args.files:
        rows, _ = load(path)
        report['files'].append(dict(file=path.name, sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
                                   results=model(rows, args.threshold)))
    args.output.write_text(json.dumps(report, indent=2) + '\n')


if __name__ == '__main__':
    main()
