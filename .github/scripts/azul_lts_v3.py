"""Strict, read-only Azul GA/LTS/CA package-metadata parser (standard library only)."""
import json
import re
import sys


MAX_RESPONSE_BYTES = 8 * 1024 * 1024


class IntegerToken:
    def __init__(self, token):
        self.token = token


def invalid_constant(token):
    raise ValueError("invalid JSON number")


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate JSON object key")
        result[key] = value
    return result


def parse_azul_lts(data):
    """Validate raw JSON, preserving lexical integer tokens through parsing."""
    if not isinstance(data, bytes) or not data or len(data) > MAX_RESPONSE_BYTES:
        raise ValueError("invalid or oversized Azul LTS metadata")
    value = json.loads(data, parse_int=IntegerToken, parse_constant=invalid_constant,
                       object_pairs_hook=unique_object)
    if not isinstance(value, list) or not value or len(value) >= 100:
        raise ValueError("Azul LTS package response empty or potentially truncated")
    majors = []
    for row in value:
        version = row.get("java_version") if isinstance(row, dict) else None
        if (not isinstance(version, list) or not version
                or any(not isinstance(part, IntegerToken)
                       or not re.fullmatch(r"0|[1-9][0-9]*", part.token)
                       for part in version)):
            raise ValueError("malformed Azul Java version")
        major = int(version[0].token)
        if major < 1:
            raise ValueError("malformed Azul Java version")
        if (row.get("availability_type") != "CA"
                or row.get("release_status", "ga") != "ga"
                or row.get("support_term", "lts") != "lts"):
            raise ValueError("Azul response contradicts GA/LTS/CA query")
        majors.append(major)
    return str(max(majors))


def parse_curl_azul_lts(data):
    """Require curl's exact trailing status record and parse only bounded raw JSON."""
    trailer = b"\n200\n"
    if (not isinstance(data, bytes)
            or len(data) > MAX_RESPONSE_BYTES + len(trailer)
            or not data.endswith(trailer)):
        raise ValueError("Azul metadata HTTP status is not 200 or response is oversized")
    return parse_azul_lts(data[:-len(trailer)])


if __name__ == "__main__":
    try:
        # curl writes one five-byte status record after the response body.
        # Read at most the payload cap, that record, and one overflow byte.
        print(parse_curl_azul_lts(sys.stdin.buffer.read(MAX_RESPONSE_BYTES + 6)))
    except (ValueError, RecursionError, UnicodeError) as exc:
        print(f"invalid Java LTS metadata: {exc}", file=sys.stderr)
        sys.exit(1)
