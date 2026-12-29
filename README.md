# roughtime-client (Clojure)

A UDP-only Clojure CLI client for [Roughtime](https://www.rfc-editor.org/rfc/rfc10049.html) servers.
It crafts a request, verifies the response, and prints the verified time and skew.
A failed single request prints a diagnostic to standard error and exits with status 1.

While this may be used as a CLI client, its primary purpose is to demonstrate how to make Roughtime requests in client applications.

<img src="./examples/out.gif" alt="Terminal Demo" width="800">

## Quick start

Run these commands from the client checkout with the Clojure CLI
(`clj` or `clojure`). The CLI downloads [roughtime-protocol 0.5.0](https://clojars.org/com.sturdystats/roughtime-protocol/versions/0.5.0)
from Clojars. This release supports Ed25519 and [experimental P-384](#experimental-p-384).
The default chain uses Ed25519.

```bash
# Query a named server from the built-in ecosystem:
clj -M:run :server-name SturdyStatistics

# Verbose (pretty-print request/response frames):
clj -M:run :server-name SturdyStatistics :print-request :print-response

# Chain a request through known servers
clj -M:run :chain
```

The first command prints a result like this one from the [recorded exchange](#examples).

```
{:response-version 2147483660,
 :skew 0,
 :online-key-expires-in "1d 22h",
 :maxt 1768623487N,
 :midp 1768457531N,
 :midp-micros 1768457531000000N,
 :radi-micros 10000000,
 :local-time 1768457531}
```

`:response-version` is the numeric wire version of the verified reply.
Google is `0`. The example shows the typed format used by drafts 14–19,
`2147483660` (`0x8000000c`). A verified fallback still succeeds.
The client prints the requested and selected versions to standard error
so the result on standard output stays readable as EDN.

A typed reply must select a shared version whenever the request and
the server's signed version list overlap.

You can also pass explicit server parameters (no ecosystem lookup):

```bash
clj -M:run :address "roughtime.int08h.com:2002" :public-key "AW5uAoTSTDfG5NfY1bTh08GUnOqlRb+HVhbJ3ODJvsE=" :version-no "0x8000000c" :protocol "udp"
```

## RFC v1 and typed drafts

Run `clojure -M:run --help` to see examples for both wire versions.

Use the server's advertised UDP address and set `KEY` to its trusted Base64
Ed25519 public key. These examples use [UDP 5319 for RFC v1](https://www.rfc-editor.org/rfc/rfc10049.html#section-12.1)
and UDP 2002 for a conventional draft endpoint.

```bash
# RFC 10049 v1
clojure -M:run --address 127.0.0.1:5319 --public-key "$KEY" \
  --version-no 1 --print-request --print-response

# Typed drafts 14–19
clojure -M:run --address 127.0.0.1:2002 --public-key "$KEY" \
  --version-no 0x8000000c --print-request --print-response
```

For a single [development server](https://github.com/Sturdy-Statistics/roughtime-server#quick-start),
use its actual listening port in both commands.
`--version-no` offers exactly one version. It never changes the destination
port. When overriding a preset, supply `--address` too if the port differs.

Check the printed request, signed reply and final result together.

| Format | Request `VER` | Signed `SREP.VER` | Result `:response-version` |
| --- | --- | --- | ---: |
| RFC v1 | `["1"]` | `"1"` | `1` |
| Typed draft | `["0x8000000c"]` | `"0x8000000c"` | `2147483660` |

`SREP.VERS` lists the server's supported versions. A draft-only server may
answer a v1 request with a verified draft fallback. In that case the CLI
exits successfully, reports `2147483660` in the result and writes
`Version fallback from 0x00000001 to 0x8000000c` to standard error.
For an exact v1 check, require `:response-version` to equal `1`.
Without the two print flags, standard output contains just the result as EDN.
If verification still fails after retries, the CLI prints no result and exits with status 1.

## Experimental P-384

Query the dedicated Sturdy Statistics server at `roughtime384.sturdystatistics.com:5319`
with its pinned P-384 key.

```bash
clj -M:run :server-name SturdyStatistics-p384
```

For another [Roughenough P-384](https://github.com/int08h/roughenough/blob/aa28f53a3ce0df7f975a1d612d991ea480a35abd/doc/P384-SPEC-DELTA.md)
server, set `P384_KEY` to its trusted Base64 public key. The 52 decoded
bytes include a 49-byte compressed point followed by three zero bytes.
Use the server's actual UDP address in place of this loopback example.

```bash
clojure -M:run --address 127.0.0.1:5319 --public-key "$P384_KEY" \
  --version-no 0x80000384 --print-request --print-response
```

Both commands offer only `0x80000384` and require a verified `:response-version`
of `2147484548`. An Ed25519 reply fails verification. A preset keeps its
key type even when you override the address. For manual queries the CLI
selects the key type from the explicit wire version. In a Clojure server
map, also specify `:public-key-type "ecdsa-p384"`. The default chain still
uses five Ed25519 servers.

## Tests and public probes

Run `clojure -X:test` for the offline suite once dependencies are cached.
The [signed CLI tests](test/roughtime_client/cli_exchange_test.clj)
check the printed messages and verified result. The RFC path also covers
a signed draft fallback and a v1 reply signed with the draft context.

For the optional UDP test, check out the [server](https://github.com/Sturdy-Statistics/roughtime-server)
at `../roughtime-server`. Use the same protocol version in both applications
and run this from the client checkout.

```bash
clojure -X:test:loopback
```

The [loopback test](integration/roughtime_client/loopback_test.clj) starts
the sibling server with a disposable key on OS-assigned ports. It checks
both versions over `127.0.0.1` and `[::1]`, then shuts down the listeners.
It requires IPv4 and IPv6 loopback and uses no stored credentials or public servers.

Run `clojure -M:interop` to query the public servers explicitly. It prints
one result per preset, including the Google variants and experimental P-384.
A probe passes only when the reply verifies and matches the preset's requested
version. A fallback counts as a failure. The command exits with status 1 if
any probe fails.

### P-384 loopback with Roughenough

The [optional Rust interoperability test](roughenough/roughtime_client/roughenough_test.clj)
runs separately from the offline suite and the Ed25519 tests. From the client
checkout, build the [tested revision](https://github.com/int08h/roughenough/tree/aa28f53a3ce0df7f975a1d612d991ea480a35abd)
in a fresh directory with Rust 1.94.1 and Cargo.

```bash
git clone https://github.com/int08h/roughenough.git ../roughenough
git -C ../roughenough checkout --detach aa28f53a3ce0df7f975a1d612d991ea480a35abd
(cd ../roughenough && cargo build --locked -p roughenough-server --bin roughenough_server)

ROUGHENOUGH_SERVER="$PWD/../roughenough/target/debug/roughenough_server" \
  clojure -X:test:roughenough
```

The test starts one worker on `127.0.0.1` with Roughenough's public zero
seed in memory and stops it afterward. This identity is for local tests only.
The CLI verifies a signed reply and times out with a different valid pin
because Roughenough drops mismatched `SRV` requests. The test also checks
that the client rejects a genuine reply under that other pin.

The CLI default sends 1,036 bytes including framing. The test also sends
the 1,024-byte minimum. This revision of Roughenough accepts up to
[1,472 bytes](https://github.com/int08h/roughenough/blob/aa28f53a3ce0df7f975a1d612d991ea480a35abd/crates/roughenough-protocol/src/request.rs#L15-L23)
including the 12-byte header, so keep `--msg-size` between 1012 and 1460
when querying it.

## CLI options

Run `clj -M:run --help` for usage and the available presets. The CLI accepts
both `:server-name` and `--server-name` style options, including short aliases
such as `:s` and `-s`. An unknown option, stray argument or invalid setting
produces a diagnostic on standard error and exit status 1 before any query.

The defaults are

```clojure
{:protocol "udp"
 :msg-size 1024
 :print-request false
 :print-response false}
```

| Option            | Alias | Type    | Default | Description                                                       |
|-------------------|-------|---------|---------|-------------------------------------------------------------------|
| `:server-name`    | `:s`  | string  | —       | Name from the built-in ecosystem (see below).                     |
| `:address`        | `:a`  | string  | —       | `host:port` or `[IPv6]:port` with a port from 1 to 65535. |
| `:protocol`       | `:p`  | string  | `udp`   | UDP only, case-insensitive. |
| `:public-key`     | `:k`  | base64  | —       | Server's 32-byte Ed25519 or 52-byte experimental P-384 public key. |
| `:version-no`     | `:V`  | string  | —       | One wire version in decimal or hexadecimal, e.g. `1` for RFC v1. |
| `:msg-size`       | `:n`  | long    | `1024`  | Padded message size in bytes, excluding the IETF header. |
| `:print-request`  | —     | boolean | `false` | Pretty print the serialized request map/frame.                    |
| `:print-response` | —     | boolean | `false` | Pretty print the server response (CERT, SREP, PATH, etc.).        |
| `:chain`          | —     | boolean | `false` | Use alone to run the default two-pass chain. |
| `:help`           | `:h`  | boolean | `false` | Print help and exit without contacting a server. |

### Selection logic

Explicit options take precedence over the named server's settings. The
client fills in any remaining values from the defaults above.

To query a local instance with the same public key and wire version as
the SturdyStatistics preset, override just the destination.

```bash
clj -M:run :server-name SturdyStatistics :address "127.0.0.1:2002"
```

You can also override `:public-key` and `:version-no` within the preset's
key type. To change key types, omit the preset and supply `:address`,
`:public-key` and `:version-no` together.

Use `0` for Google, `1` for RFC v1 and `0x8000000c` (`2147483660`) for the
typed format used by drafts 14–19. Draft 01 uses `0x80000001`. The CLI rejects
`12` and any other wire number outside the loaded library's supported list.

**Untyped drafts 12 and 13 are unsupported.** They share the same wire
ID as drafts 14–19. A missing `TYPE` could indicate either an older reply
or a malformed typed reply. For this ID the client sends `TYPE=0` and
requires `TYPE=1` in the response.

The final message size must be a multiple of four. The CLI accepts
1024–2048 bytes for Google and 1012–2048 for IETF drafts and RFC v1.
All supported IETF versions add a 12-byte header to the UDP payload.
The 2048-byte ceiling matches the server's default maximum. If you override
a preset's version, the client checks the message size against that version.

The client accepts DNS names and IPv4 addresses. IPv6 literals require
brackets, for example `"[::1]:2002"`.

### UDP retries

The client uses UDP only. A timeout never triggers a TCP connection.
The protocol verifies each response and allows up to three attempts per
query with [RFC 10049 §5 backoff](https://www.rfc-editor.org/rfc/rfc10049.html#section-5).
The minimum retry interval starts
at one second and grows by a factor of 1.5 after each subsequent failure,
up to 24 hours. The client remembers failures by public key across queries,
ports and versions in the same process. Only a verified reply resets the interval.
Each new CLI process starts with an empty history.

### Future CLI work

The client uses `babashka.cli`. Evaluate whether `clojure.tools.cli` could
simplify argument parsing while preserving keyword options and Base64 padding.
Use the [offline CLI tests](test/roughtime_client/cli_test.clj) to check that
malformed arguments still fail before any query.

## Built-in ecosystem

**Cloudflare migration.** Replace `--server-name Cloudflare` with
`--server-name Cloudflare-goog`. The client rejects the retired draft name
before sending a request. The Google preset uses the same public key and
UDP endpoint. The draft 08 and 11 replies we received omitted the required
nonce echo. Draft 11 replies also reported a one-second radius instead of
the required minimum of three seconds.
See the [protocol notes](https://github.com/Sturdy-Statistics/roughtime-protocol#cloudflare-preset).

Use `--server-name` (or `-s`) with one of these case-sensitive names.
Run `clojure -M:run --help` to see the names in the loaded protocol library.

| Wire version | UDP port | Presets |
| --- | ---: | --- |
| RFC v1 (`1`) | 5319 | `Alastyr`, `GNPK`, `Inutile-US-v1`, `SturdyStatistics-v1`, `TXRyan-v1`, `TimeNL`, `roughtime.se-v1`, `teax-v1` |
| [Experimental P-384](#experimental-p-384) (`0x80000384`) | 5319 | `SturdyStatistics-p384` |
| Typed drafts 14–19 (`0x8000000c`) | 2002 | `Inutile-ES`, `Inutile-FR`, `Inutile-UK`, `Inutile-US`, `SturdyStatistics`, `TXRyan`, `int08h`, `roughtime.se`, `teax` |
| Google (`0`) | 2002 | `SturdyStatistics-goog`, `TXRyan-goog`, `int08h-goog` |
| Google (`0`) | 2003 | `Cloudflare-goog` |

```bash
clojure -M:run -s SturdyStatistics-v1
clojure -M:run -s Inutile-FR
```

The protocol library [pins each server's public key](https://github.com/Sturdy-Statistics/roughtime-protocol#preset-key-sources).
The `-v1` presets reuse the keys of their respective draft presets.
Each Inutile region has its own key under the same operator.

## Request Chaining

Run the default chain with

```bash
clj -M:run :chain
```

The default chain queries five operators using three wire formats.
It requests RFC v1 from `TimeNL`, `SturdyStatistics-v1` and `TXRyan-v1`,
the typed draft from `roughtime.se` and Google Roughtime from `Cloudflare-goog`.

The client shuffles these five presets once and visits them twice in that
order. For example, `A B C D E A B C D E` is one chain of ten requests.
The sixth request depends on the fifth reply. A conflict can span both
passes even when each pass looks consistent in isolation.

The first request uses a random nonce. Each subsequent request uses
SHA-512 over the previous verified response packet (including any header)
followed by 32 fresh random bytes. The client takes the first 32 digest
bytes for modern versions and all 64 for legacy versions that require
longer nonces. Each subsequent entry retains its random bytes as `:rand`
alongside the exchange so the link can be checked later.

The interval for each verified reply is `:midp-micros` plus or minus
`:radi-micros`. Both are in microseconds. Google uses Unix microseconds,
drafts 00–07 encode the midpoint as a Modified Julian Date, and drafts 08
onward and RFC v1 use Unix seconds. The protocol converts all three formats before
the client compares intervals.

The table shows each reply's `:response-version` in hexadecimal. A fallback
notice on standard error identifies the server and both versions.
`:lower-limit` and `:upper-limit` are in decimal seconds
relative to the local clock reading for that reply. The local reading
has whole-second precision. A midpoint 0.25 seconds ahead of that reading
with a 0.5-second radius produces limits of −0.25 and 0.75 seconds.

The client checks every pair in query order, including nonadjacent replies,
using the [causal ordering rule in RFC 10049 §8.2](https://www.rfc-editor.org/rfc/rfc10049.html#section-8.2).
Time can pass between replies, so their intervals may be disjoint. A
contradiction occurs only when the earlier reply's lower bound exceeds the
later reply's upper bound. Equal endpoints are consistent. The client prints
the conflicting intervals and their gap in microseconds. A conflict alone
cannot establish which server gave an incorrect time.

### Chain results

The CLI prints the table to standard output and sends diagnostics to
standard error. The library returns a map without printing anything.

| Exit code | `:status` | Meaning |
| --- | --- | --- |
| 0 | `:consistent` | Every exchange succeeded and the intervals permit the query order. |
| 1 | `:failed` | The chain stopped at a timeout, invalid reply, excessive delay or other request error. |
| 2 | `:inconsistent` | All exchanges succeeded and at least one pair contradicts the query order. |

```clojure
(require '[roughtime-client.chain :as chain])
(def result (chain/run-chained-request-default))
(select-keys result [:status :conflicts])
```

For an explicit sequence, call `(chain/run-chained-request servers initial-nonce)`
with a sequence of server maps. The client uses exactly that order and count.
Pass `nil` to generate the first nonce or supply a byte array of the length
required by the first server. When a server has no name, the table and
diagnostics use its first UDP address. The original server map is preserved.

`:chain` holds the accepted replies in order. On failure the result also
retains the `:failed-server` map and the original exception in `:error`.

Each chain exchange has a three-second limit. A monotonic clock measures
the time from request construction through DNS, all retries and waits,
and decoding of the final reply. The final signature check is excluded.
The protocol uses this limit to decide whether it can retry.
A verified reply arriving after the limit stops the
chain with `:failed` (exit 1). The client keeps it in `:delayed-entry`
and checks it against every earlier reply for contradictions. The CLI
reports the delay, any fallback notice and any conflicts on standard error.
Only accepted replies appear in `:chain` and the table.

Each conflict has a positive `:gap-micros` and zero-based `:earlier-index`
and `:later-index` into `(chain/verified-replies result)`. This vector
contains the accepted replies followed by the delayed reply, if present.
In that case, index `(count (:chain result))` identifies the delayed reply.
The CLI numbers replies from one.

Example output showing the first five rows of a successful chain

```
Signed timestamps are consistent with query order.

|                :name |                                  :public-key | :response-version | :lower-limit | :upper-limit | :expires-in |
|----------------------+----------------------------------------------+-------------------+--------------+--------------+-------------|
|      time.txryan.com | iBVjxg/1j7y1+kQUTBYdTabxCppesU/07D4PMDJk2WA= |        0x00000001 |           -3 |            3 |     10h 19m |
|         roughtime.se | S3AzfZJ5CjSdkJ21ZJGbxqdYP/SoE8fXKY0+aicsehI= |        0x8000000c |           -1 |            1 |      1mo 4d |
|    Sturdy-Statistics | NqIjwLopQn6yQChtE21Mb97dAbAPe5UOuTa0tOakgD8= |        0x00000001 |          -10 |           10 |      7d 22h |
| Cloudflare-Roughtime | 0GD7c3yP8xEc4Zl2zeuN2SlLvDVVocjsPSL8/Rl/7zg= |        0x00000000 |       -0.811 |        1.189 |      3h 32m |
|     TimeNL-Roughtime | v2CievhgKsxzlWPwIkYFUXeA51Akhkv5uhJCj1/kbiY= |        0x00000001 |           -3 |            3 |      7h 43m |
```

## Examples

Here is the full exchange behind the [quick start](#quick-start) result.
The request's `VER` lists offered versions. The signed response's `VER`
gives the selected version and `VERS` lists supported versions.

```bash
clj -M:run :server-name SturdyStatistics :print-request :print-response
```

```
==== REQUEST ====
{"VER" ["0x8000000c"],
 "SRV"
 ["4a4344b8 ed36a263 cae105a2 92fe2661"
  "d964691d be07548f 43b5b523 2671f3ab"],
 "NONC"
 ["5e74bbfb 6902f802 9c464d0c e0a94bf5"
  "a4f2f803 fff56505 13d319c8 824dcfff"],
 "TYPE" 0,
 "ZZZZ" "0{912}"}

==== RESPONSE ====
{"SIG"
 ["2359bfd7 f3c4fa29 6847c016 40938256"
  "344c5c91 cdede673 372fc79f 4332a482"
  "7f2ffc4d 478c2295 413d57d5 505170ff"
  "aa11f3e2 c609453d be14192c 2edb060e"],
 "NONC"
 ["5e74bbfb 6902f802 9c464d0c e0a94bf5"
  "a4f2f803 fff56505 13d319c8 824dcfff"],
 "TYPE" 1,
 "PATH" [],
 "SREP"
 {"VER" "0x8000000c",
  "RADI" 10,
  "MIDP" 1768457531,
  "VERS"
  ["0"
   "0x80000001"
   "0x80000002"
   "0x80000003"
   "0x80000004"
   "0x80000006"
   "0x80000008"
   "0x80000009"
   "0x8000000a"
   "0x8000000b"
   "0x8000000c"],
  "ROOT"
  ["f5681bf4 c46ee065 3f21988c 23ed8708"
   "9461c0c8 b2267f4e f2720269 0105d74f"]},
 "CERT"
 {"SIG"
  ["c8735ec3 502f2b25 c4855de8 91e8ce24"
   "cf6b09c9 c954a958 ef7915ad f47c1097"
   "7f74063c e4b5c528 e3075c6f 0ca93ef3"
   "074892f6 4cb2608a 10a6ea36 0132c406"],
  "DELE"
  {"PUBK"
   ["c51da875 891887e1 9557784c d8e3b163"
    "990dd688 851633f6 dcced7de fcd9fcc2"],
   "MINT" 1768450687,
   "MAXT" 1768623487}},
 "INDX" 0}

==== RESULT ====
{:response-version 2147483660,
 :skew 0,
 :online-key-expires-in "1d 22h",
 :maxt 1768623487N,
 :midp 1768457531N,
 :midp-micros 1768457531000000N,
 :radi-micros 10000000,
 :local-time 1768457531}
```

Direct parameters (no ecosystem):

```bash
# Loopback example (adjust to your server):
clj -M:run :address "127.0.0.1:2002" :protocol "udp" :public-key "dWPfGcRTe9nbILRO3cyJsWFHUnSF2AEKQ6g2530UNHA=" :version-no "0x8000000c"

# Public server (int08h):
clj -M:run :version-no "0x8000000c" :public-key "AW5uAoTSTDfG5NfY1bTh08GUnOqlRb+HVhbJ3ODJvsE=" :address "roughtime.int08h.com:2002"
```

## License

Apache License 2.0

Copyright © Sturdy Statistics

<!-- Local Variables: -->
<!-- fill-column: 100000 -->
<!-- End: -->
