# Cathode Lua Sandbox (`cathode.sandbox`)

Capability-sandboxed Lua 5.1 evaluator for Cathode `tv_eval`, built directly on `anomalyco/blood` `v0.0.25` `pkg/lua` (`caps: []`).

## Exported API (`namespace cathode.sandbox`)

Package manifest: [`package.blood`](package.blood) (`name: "cathode.sandbox"`, `caps: []`, `test_caps: [.Random]`, `Dep { name: "lua", source: .Blood, caps: [] }`).

### Entrypoints

```blood
/// Primary entrypoint for stateful/effectful gateway wiring (supports Shared<Mutex<...>> and
/// host capabilities like std.sys.Net / std.sys.Clock inside the caller's TvCallback layer).
pub fn cathode.sandbox.eval(
    code: str,
    config: Config = Config {},
) -> EvalResult needs { std.sys.Random, TvCallback } fails { Error }

/// Like `eval`, with a JSON object exposed to the script as the global `args` table.
pub fn cathode.sandbox.eval_with_args(
    code: str,
    args_json: str,
    config: Config = Config {},
) -> EvalResult needs { std.sys.Random, TvCallback } fails { Error }

/// Convenience entrypoint taking a direct synchronous non-capturing function callback.
pub fn cathode.sandbox.eval_fn(
    code: str,
    callback: fn(str, str) -> str,
    config: Config = Config {},
) -> EvalResult needs { std.sys.Random } fails { Error }

/// Deterministic/pre-seeded entrypoint taking an explicit SipHash key.
/// `eval_with_key_and_args` also takes `args_json`.
pub fn cathode.sandbox.eval_with_key(
    code: str,
    key: std.crypto.SipKey,
    config: Config = Config {},
) -> EvalResult needs { TvCallback } fails { Error }
```

### Synchronous `tv.*` Callback Service

```blood
pub service TvCallback {
    /// method:    one of TV_METHODS, such as "keys"
    /// args_json: RFC 8259 JSON array of positional Lua arguments, e.g. `[["DPAD_DOWN"],40]`
    /// returns:   RFC 8259 JSON value string, OR `{"error":"<message>"}` to raise a catchable
    ///            Lua host error (`ErrorKind.Host` when uncaught).
    fn invoke(method: str, args_json: str) -> str
}

pub layer TvCallback.FromFn(cb: fn(str, str) -> str): TvCallback
```

### Types & Defaults

```blood
@derive(Copy, Eq, Show)
pub enum ErrorKind { Syntax, Runtime, Limit, Host, Entropy }

@derive(Eq)
pub struct Error {
    pub kind: ErrorKind
    pub message: str
    pub logs: Vec<str>
    pub logs_truncated: bool
}

@derive(Eq)
pub struct EvalResult {
    pub result_json: str
    pub logs: Vec<str>
    pub logs_truncated: bool
    pub host_calls: u64
}

@derive(Eq)
pub struct Config {
    pub max_steps: u64 = 2_000_000
    pub max_depth: u64 = 64
    pub max_tables: u64 = 16_384
    pub max_mem_bytes: u64 = 16_777_216           // 16 MiB
    pub max_code_bytes: u64 = 65_536              // 64 KiB
    pub max_log_lines: u64 = 256
    pub max_log_bytes: u64 = 65_536               // 64 KiB
    pub max_result_json_bytes: u64 = 262_144      // 256 KiB
    pub max_host_calls: u64 = 256
    pub max_callback_args_bytes: u64 = 262_144    // 256 KiB
    pub max_callback_response_bytes: u64 = 4_194_304 // 4 MiB
}
```

## Wiring in the Parent Gateway

```blood
layer GatewayTv(rt: Shared<Mutex<GatewayRuntime>>): cathode.sandbox.TvCallback
    needs { std.sys.Net, std.sys.Clock }
{
    fn invoke(method: str, args_json: str) -> str {
        // Dispatch method ("state", "launch", ...) with positional args_json,
        // returning a JSON value string or `{"error":"..."}`.
        dispatch_tv_method(rt, method, args_json)
    }
}

let out = provide { GatewayTv(rt.share()) } {
    cathode.sandbox.eval(script_code)?
}
// out.result_json, out.logs, out.logs_truncated, out.host_calls
```

## Bound `tv.*` API & JSON Protocol

Every method in `TV_METHODS` ([`types.blood`](types.blood)) is bound on the global `tv`. The [main README](../../README.md#three-tools) describes each one.

- **Arguments (`Lua -> JSON`):** Positional arguments serialize to a JSON array (`tv.state()` -> `"[]"`, `tv.keys({"HOME"}, 40)` -> `[["HOME"],40]`). Exact integers within `[-2^53+1, 2^53-1]` serialize without `.0`; `-0.0` normalizes to `0`.
- **Tables (`Lua -> JSON`):** Non-empty tables with contiguous integer keys `1..N` serialize as JSON arrays in `1..N` order. Other non-empty tables require UTF-8 string keys and serialize as JSON objects with lexicographically sorted keys (deterministic despite randomized SipHash ordering). Empty Lua `{}` serializes as `{}` (standard `lua-cjson` convention).
- **Rejected Lua -> JSON values:** `NaN`, `±Inf`, non-UTF-8 byte strings, Lua functions, cyclic tables, and tables with non-string / sparse mixed keys fail cleanly with an error.
- **Callback responses (`JSON -> Lua`):** Top-level JSON objects containing a string `"error"` key (e.g. `{"error":"inspection_unavailable"}`) raise a catchable `lua.Error.host(msg)` so Lua scripts can handle failures with `pcall`/`xpcall`; uncaught errors surface as `ErrorKind.Host`. JSON arrays map to 1-indexed Lua tables; JSON `null` maps to `nil`.

## Security & Isolation

- **Fresh VM per call:** Every `eval` constructs a brand-new `lua.Vm` and drops it on exit; no globals persist across calls.
- **Zero ambient capabilities (`caps: []`):** Both `cathode.sandbox` and `pkg/lua` compile with `caps: []`. Scripts have no `io`, `os`, `debug`, `package`, `require`, `dofile`, `loadfile`, `load`, `loadstring`, `setfenv`, `getfenv`, or `coroutine`. Internal `__cathode_tv_*` bindings are deleted from `_G` during bootstrap.
- **OS-random SipHash & RNG seeding:** `eval` and `eval_fn` draw a fresh 128-bit `std.crypto.SipKey.random()` (`getentropy` via `std.sys.Random`) per VM for table/string hash-flooding resistance, and derive a per-VM `math.random` seed from it.
- **Uncatchable limits:** Exceeding `max_steps`, `max_depth`, `max_tables`, `max_mem_bytes`, `max_host_calls`, or payload caps raises `ErrorKind.Limit`, which Lua `pcall`/`xpcall` cannot catch.

## Known Limitations

1. **External wall-clock timeout required:** `pkg/lua` enforces step/memory/depth/table budgets, not wall-clock time, and host callbacks (`tv.sleep`, `tv.wait_for_app`, `tv.wait_for_text`, network I/O) block synchronously. The parent gateway must enforce the 10s default / 20s max wall-clock timeout externally and cap blocking callbacks against the remaining deadline.
2. **Blood `fn(...)` vs capturing closures:** Blood forbids storing capturing closures in `layer` frames; therefore `eval_fn` accepts a non-capturing `fn(str, str) -> str`, while stateful/effectful gateway callbacks must wire via `pub service TvCallback` + `eval`.
3. **Empty Lua table ambiguity:** Lua 5.1 has a single table type, so `{}` always encodes as JSON `{}` (not `[]`). Gateway handlers accepting array parameters (e.g. `tv.keys`) should accept `{}` as empty if scripts may pass `{}`.
4. **Lua 5.1 / `pkg/lua` subset:** `pkg/lua` is marked *early* in Blood `v0.0.25`; coroutines, userdata, weak tables (`__mode`), and `__gc` finalizers are unsupported. `std.crypto.SipKey` is marked pre-alpha/unaudited in Blood `v0.0.25`.
5. **Single return value:** Only the script's first return value is converted to `result_json` (matching `pkg/lua`'s `Vm.eval_with_host`); trailing multiple return values are ignored.

## Build & Test

From the repository root (with Blood `v0.0.25` toolchain):

```sh
blood check gateway/sandbox/
blood test gateway/sandbox/
blood lint gateway/sandbox/
```
