[![Logisim-evolution](img/logisim-evolution-logo.png)](https://github.com/logisim-evolution/logisim-evolution)

---

# Agent connection (MCP server) #

* [« Go back](../README.md)

Logisim-evolution can run an embedded [Model Context Protocol](https://modelcontextprotocol.io) server so that
coding agents (Claude Code, Claude Desktop, Codex, ChatGPT and others) can inspect, edit, simulate and render
circuits in the running application. Enable it under `Help -> Agent Connection`; the dialog shows ready-to-copy
client configurations. The server listens on `127.0.0.1` only (Streamable HTTP at `/mcp`, optional bearer
token); clients that launch a command can use the bundled stdio bridge.

## Project targeting (safety rule) ##

* Every open project gets a **stable id** such as `p1`, returned by `new_project`, `open_project` and
  `list_projects`. Ids are never reused within a session, so closing a window does not shift other ids.
* **Every tool that changes anything requires an explicit `project`.** Edits never fall back to the active
  window, so an agent cannot accidentally modify a different file the user has open.
* Read-only tools may omit `project`; they then use the active window and say so in the response
  (`"project": {"id": ..., "defaulted": ...}`).
* `project` may also be a unique project name or the absolute `.circ` path. A name shared by several open
  projects is rejected with a list of the candidates. Numeric indices are not accepted.

## Component ids ##

`get_circuit` and `add_component` return a stable id per component, e.g. `RAM#1` or `AND Gate#3`. The id
survives moves (in the GUI or via `move_component`), attribute changes and undo/redo for the whole session.
The legacy location form `Type@x,y` (returned as `alias`) and unique labels are also accepted. When a
reference cannot be resolved, the error lists the ids that exist in that circuit.

## Tools ##

`R` = read-only, `D` = destructive (MCP `readOnlyHint` / `destructiveHint` annotations).

| Tool | | What it does |
|---|---|---|
| `list_projects` | R | Open projects with ids, files, dirty flags and circuits. |
| `new_project` | | Open a new empty project window; returns its id. |
| `open_project` | | Open a `.circ` file. If it is already open, returns the existing project (`alreadyOpen: true`) **without reloading**. Load problems (bad XML, missing libraries) are returned as errors instead of Logisim dialogs. If an autosave from an earlier session exists, the call is refused unless `autosave` is `"load"` or `"ignore"` (the autosave is never deleted). |
| `save_project` | | Save to the project's file, or to `path`. |
| `close_project` | D | Close a window. Refuses when there are unsaved changes unless `discard_changes: true`. |
| `reload_project` | D | Re-read the file from disk into the same window (same project id). Drops unsaved edits, undo history and live RAM contents; refuses when dirty unless `discard_changes: true`. The file is loaded before anything is replaced, so a failed reload leaves the project unchanged. Takes the same `autosave` option as `open_project`. |
| `get_project_xml` | R | The project as `.circ` XML. |
| `list_libraries`, `describe_component` | R | Component types and their attributes. |
| `create_circuit`, `rename_circuit` | | Add / rename a circuit (undoable). |
| `delete_circuit` | D | Remove a circuit; fails if it is the only one or is used as a subcircuit. |
| `show_circuit`, `set_main_circuit` | | Show a circuit / make it the main circuit. |
| `get_circuit` | R | Components (id, type, location, attributes, ports with coordinates) and wires. |
| `diff_circuit` | R | Changes since the last save (components added/removed/moved, attribute changes, wires added/removed), compared with the file on disk. |
| `check_circuit` | R | Width mismatches, output pins showing error/unknown values, unconnected ports, dangling wire ends, ports on a wire's interior, overlapping components, wire crossings without a junction. |
| `add_component`, `set_attributes`, `move_component` | | Place, configure and move components. `set_attributes` uses the same undoable path as the Properties panel, so live RAM contents are kept. |
| `add_wires`, `connect` | | Add wires / auto-route a wire between two ports. Both return `warnings` (see below). |
| `delete` | D | Delete components by id and wires by endpoints. |
| `undo`, `redo` | | Undo / redo in the project. |
| `simulate`, `truth_table` | R | Evaluate in a fresh, isolated simulation; never touches the GUI simulation. |
| `run_test_vectors` | R | Run a test vector (text or file path; same format and semantics as `Simulate -> Test Vector` / `-w`, `--test-vector`) in an isolated simulation. Returns per-row pass/fail with expected vs. actual values, failures first. |
| `poke_inputs`, `tick_clock`, `reset_simulation` | | Drive the live GUI simulation. |
| `read_live_values` | R | Pin values in the live GUI simulation. |
| `read_memory` | R | RAM (live) or ROM contents as hex words. |
| `write_memory` | | Write RAM (live; not undoable, not saved with the project) or ROM (its `contents` attribute; undoable and saved). |
| `export_memory`, `import_memory` | | Save / load memory contents as a `v3.0 hex words` file, e.g. to keep RAM contents across a reload. |
| `render_circuit` | R | PNG image of a circuit. |

### Wiring warnings ###

Logisim connects a wire to every port or wire end that lies on it, while two wires that merely cross do not
connect. `add_wires` and `connect` therefore report, before committing:

* `passesThroughPort` / `passesThroughWireEnd` – the new wire runs over a port or wire end and **will connect** there;
* `tJunction` – the new wire ends on the middle of an existing wire (the nets join);
* `overlapsWire` – the new wire runs along an existing wire (the nets merge);
* `crossesWire` – the new wire crosses an existing one **without** connecting;
* `danglingEnd` – an end that touches nothing.

### Memory notes ###

RAM contents belong to the simulation of the circuit as shown at top level (the same state the GUI displays
when that circuit is opened). They are cleared by `reset_simulation` and lost on `reload_project`; use
`export_memory` / `import_memory` to keep them. ROM contents are part of the project file.
