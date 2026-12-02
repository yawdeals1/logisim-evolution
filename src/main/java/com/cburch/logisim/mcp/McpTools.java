/*
 * Logisim-evolution - digital logic design tool and simulator
 * Copyright by the Logisim-evolution developers
 *
 * https://github.com/logisim-evolution/
 *
 * This is free software released under GNU GPLv3 license
 */

package com.cburch.logisim.mcp;

import com.cburch.logisim.circuit.Circuit;
import com.cburch.logisim.circuit.CircuitAttributes;
import com.cburch.logisim.circuit.CircuitMutation;
import com.cburch.logisim.circuit.CircuitState;
import com.cburch.logisim.circuit.Simulator;
import com.cburch.logisim.circuit.TestVectorEvaluator;
import com.cburch.logisim.circuit.WidthIncompatibilityData;
import com.cburch.logisim.circuit.Wire;
import com.cburch.logisim.comp.Component;
import com.cburch.logisim.comp.ComponentDrawContext;
import com.cburch.logisim.comp.ComponentFactory;
import com.cburch.logisim.comp.EndData;
import com.cburch.logisim.data.Attribute;
import com.cburch.logisim.data.AttributeSet;
import com.cburch.logisim.data.BitWidth;
import com.cburch.logisim.data.Location;
import com.cburch.logisim.data.TestException;
import com.cburch.logisim.data.TestVector;
import com.cburch.logisim.data.Value;
import com.cburch.logisim.file.Loader;
import com.cburch.logisim.file.LogisimFileActions;
import com.cburch.logisim.instance.Instance;
import com.cburch.logisim.instance.StdAttr;
import com.cburch.logisim.prefs.AppPreferences;
import com.cburch.logisim.proj.Project;
import com.cburch.logisim.proj.ProjectActions;
import com.cburch.logisim.proj.Projects;
import com.cburch.logisim.std.wiring.Clock;
import com.cburch.logisim.std.wiring.Pin;
import com.cburch.logisim.tools.AddTool;
import com.cburch.logisim.tools.Library;
import com.cburch.logisim.tools.SetAttributeAction;
import com.cburch.logisim.util.StringUtil;
import com.cburch.logisim.util.SyntaxChecker;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import javax.swing.JComboBox;
import javax.swing.SwingUtilities;

/** The MCP tools exposed by Logisim-evolution. All model access happens on the Swing EDT. */
final class McpTools {

  static final String INSTRUCTIONS =
      """
      This server controls a running Logisim-evolution instance (digital logic designer and \
      simulator).

      PROJECT TARGETING: every open project has a stable id such as "p1" (from list_projects, \
      new_project or open_project). Every tool that changes anything REQUIRES an explicit \
      'project' (use the id); edits never fall back to the active window. Read-only tools \
      default to the active window and report which project they used. Indices are not \
      accepted, and a name shared by several open projects is rejected as ambiguous.

      COMPONENT IDS: get_circuit/add_component return stable ids such as "RAM#1" that survive \
      moves (GUI or move_component), attribute changes and undo/redo for the session. The legacy \
      location form "Type@x,y" and unique labels are also accepted.

      Workflow: list_projects, then get_circuit to see components, their ports (with absolute \
      x/y coordinates) and wires. Use list_libraries / describe_component to find component \
      types and attributes. Coordinates snap to a 10-pixel grid; wires connect only where an \
      END lies on a port or wire. Beware: a wire whose middle passes over a port or another \
      wire's end gets CONNECTED there, while two wires simply crossing do NOT connect; \
      add_wires/connect return 'warnings' for both. Prefer 'connect' to wire two ports. Verify \
      with simulate / truth_table / run_test_vectors (isolated, do not touch the GUI \
      simulation) and check_circuit; render_circuit shows the schematic; diff_circuit lists \
      changes since the last save. RAM/ROM contents: read_memory / write_memory (RAM writes \
      are live and not undoable; ROM writes are undoable), import_memory / export_memory for \
      "v3.0 hex words" files. Give pins a 'label' so they can be addressed by name. All circuit \
      edits are undoable in the GUI.""";

  private interface Handler {
    Object run(Call c) throws Exception;
  }

  /** How a tool affects state, for MCP annotations and project-targeting rules. */
  enum Kind {
    READ,
    WRITE,
    DESTRUCTIVE
  }

  private record ToolDef(String name, String description, Map<String, Object> schema,
      Kind kind, Handler handler) {
    boolean readOnly() {
      return kind == Kind.READ;
    }
  }

  /** One tool invocation: its arguments plus the project it ended up using. */
  static final class Call {
    final ToolDef tool;
    final Map<?, ?> a;
    volatile Project project;
    volatile boolean defaulted;

    Call(ToolDef tool, Map<?, ?> a) {
      this.tool = tool;
      this.a = a;
    }
  }

  private final Map<String, ToolDef> tools = new LinkedHashMap<>();
  final McpRegistry reg = new McpRegistry();

  McpTools() {
    register();
  }

  /** Makes a window-less project addressable (used by tests and headless embedding). */
  String registerHeadlessProject(Project proj) {
    return reg.registerHeadless(proj);
  }

  // =================================================================== protocol glue

  List<Object> definitions() {
    final var list = new ArrayList<Object>();
    for (final var t : tools.values()) {
      final var ann = Json.obj("readOnlyHint", t.readOnly());
      if (!t.readOnly()) ann.put("destructiveHint", t.kind == Kind.DESTRUCTIVE);
      ann.put("openWorldHint", false);
      list.add(
          Json.obj(
              "name", t.name,
              "description", t.description,
              "inputSchema", t.schema,
              "annotations", ann));
    }
    return list;
  }

  Object call(Map<?, ?> params) {
    final var name = params.get("name");
    final var tool = name instanceof String n ? tools.get(n) : null;
    if (tool == null) {
      throw new McpServer.RpcException(-32602, "Unknown tool: " + name);
    }
    final var args = params.get("arguments") instanceof Map<?, ?> a ? a : Map.of();
    final var c = new Call(tool, args);
    try {
      var result = tool.handler.run(c);
      final var projInfo = c.project == null ? null : projectRef(c.project, c.defaulted);
      if (result instanceof ImageResult img) {
        final var caption = projInfo == null ? img.caption
            : img.caption + " Project: " + projInfo.get("id") + " ('" + projInfo.get("name")
                + "').";
        return Json.obj(
            "content",
            List.of(
                Json.obj("type", "image", "data", img.base64, "mimeType", "image/png"),
                Json.obj("type", "text", "text", caption)));
      }
      if (result instanceof Map<?, ?> m && projInfo != null && !m.containsKey("project")) {
        final var withProj = new LinkedHashMap<String, Object>();
        withProj.put("project", projInfo);
        for (final var e : m.entrySet()) withProj.put(String.valueOf(e.getKey()), e.getValue());
        result = withProj;
      }
      final var text = result instanceof String s ? s : Json.write(result);
      final var content = new ArrayList<Object>();
      content.add(Json.obj("type", "text", "text", text));
      if (result instanceof String && projInfo != null) {
        content.add(Json.obj("type", "text", "text", "(project " + projInfo.get("id") + " '"
            + projInfo.get("name") + "'" + (c.defaulted ? ", defaulted to the active window" : "")
            + ")"));
      }
      final var out = Json.obj("content", content);
      if (result instanceof Map<?, ?> || result instanceof List<?>) {
        out.put(
            "structuredContent", result instanceof Map<?, ?> ? result : Json.obj("items", result));
      }
      return out;
    } catch (ToolException e) {
      return toolError(e.getMessage());
    } catch (Exception e) {
      McpServer.logger.warn("MCP tool {} failed", name, e);
      return toolError(e.getClass().getSimpleName() + ": " + e.getMessage());
    }
  }

  private static Map<String, Object> toolError(String msg) {
    return Json.obj(
        "content", List.of(Json.obj("type", "text", "text", "Error: " + msg)), "isError", true);
  }

  private record ImageResult(String base64, String caption) {}

  static final class ToolException extends Exception {
    private static final long serialVersionUID = 1L;

    ToolException(String msg) {
      super(msg);
    }
  }

  private static <T> T onEdt(Callable<T> task) throws Exception {
    if (SwingUtilities.isEventDispatchThread()) return task.call();
    final var result = new AtomicReference<T>();
    final var error = new AtomicReference<Exception>();
    try {
      SwingUtilities.invokeAndWait(
          () -> {
            try {
              result.set(task.call());
            } catch (Exception e) {
              error.set(e);
            }
          });
    } catch (InvocationTargetException e) {
      throw new ToolException(String.valueOf(e.getCause()));
    }
    if (error.get() != null) throw error.get();
    return result.get();
  }

  // =================================================================== schema helpers

  private static Map<String, Object> schema(Object... props) {
    final var properties = new LinkedHashMap<String, Object>();
    final var required = new ArrayList<String>();
    for (var i = 0; i + 1 < props.length; i += 2) {
      var key = (String) props[i];
      if (key.endsWith("!")) {
        key = key.substring(0, key.length() - 1);
        required.add(key);
      }
      properties.put(key, props[i + 1]);
    }
    final var s = Json.obj("type", "object", "properties", properties);
    s.put("required", required);
    return s;
  }

  private static Map<String, Object> str(String desc) {
    return Json.obj("type", "string", "description", desc);
  }

  private static Map<String, Object> integer(String desc) {
    return Json.obj("type", "integer", "description", desc);
  }

  private static Map<String, Object> num(String desc) {
    return Json.obj("type", "number", "description", desc);
  }

  private static Map<String, Object> bool(String desc) {
    return Json.obj("type", "boolean", "description", desc);
  }

  private static Map<String, Object> anyObj(String desc) {
    return Json.obj("type", "object", "description", desc, "additionalProperties", true);
  }

  private static final Map<String, Object> PROJECT_RO =
      str("Project id from list_projects (e.g. \"p1\"); a unique name or the .circ path also "
          + "works. Optional for this read-only tool: defaults to the active window, and the "
          + "response says which project was used.");
  private static final Map<String, Object> PROJECT_RW =
      str("REQUIRED. Project id from list_projects / new_project / open_project (e.g. \"p1\"). "
          + "A unique name or the .circ path also works. Never defaults to the active window.");
  private static final Map<String, Object> CIRCUIT =
      str("Circuit name. Defaults to the circuit currently shown in the project window.");
  private static final Map<String, Object> COMPONENT =
      str("Component id from get_circuit (e.g. \"RAM#1\"); the legacy \"Type@x,y\" form or a "
          + "unique label also work.");

  private static Map<String, Object> port() {
    return Json.obj(
        "type", "object",
        "description", "A component port.",
        "properties",
            Json.obj(
                "component", COMPONENT,
                "port", integer("Port index from the component's 'ports' list.")),
        "required", List.of("component", "port"));
  }

  private static Map<String, Object> wireArray(String desc) {
    return Json.obj("type", "array", "description", desc, "items", Json.obj("type", "object",
        "properties", Json.obj("x1", integer("start x"), "y1", integer("start y"),
            "x2", integer("end x"), "y2", integer("end y")),
        "required", List.of("x1", "y1", "x2", "y2")));
  }

  // =================================================================== registration

  @SuppressWarnings("unchecked")
  private void add(String name, String desc, Map<String, Object> schema, Kind kind, Handler h) {
    final var props = (Map<String, Object>) schema.get("properties");
    if (props.containsKey("project")) {
      props.put("project", kind == Kind.READ ? PROJECT_RO : PROJECT_RW);
      final var req = (List<String>) schema.get("required");
      if (kind != Kind.READ && !req.contains("project")) req.add(0, "project");
    }
    tools.put(name, new ToolDef(name, desc, schema, kind, h));
  }

  private void register() {
    final var r = Kind.READ;
    final var w = Kind.WRITE;
    final var d = Kind.DESTRUCTIVE;

    // ---------------------------------------------------------------- projects
    add("list_projects",
        "List open projects with their stable ids (use the id as 'project' in other tools), "
            + "file, dirty flag, circuits and which one is active.",
        schema(), r, c -> onEdt(this::listProjects));

    add("new_project",
        "Open a new, empty project window. Returns its stable project id.", schema(), w,
        c -> onEdt(() -> {
          final var proj = ProjectActions.doNew(activeProjectOrNull());
          return Json.obj("project", projectRef(proj, false));
        }));

    add("open_project",
        "Open a .circ file in a new window and return its project id. If the file is ALREADY "
            + "open, nothing is reloaded: the existing project's id is returned with "
            + "alreadyOpen=true (unsaved work and live RAM contents are kept). Use "
            + "reload_project to deliberately re-read the file from disk.",
        schema("path!", str("Absolute path to a .circ file."), "autosave", AUTOSAVE), w,
        c -> onEdt(() -> {
          final var file = new File(reqString(c.a, "path"));
          if (!file.isFile()) throw new ToolException("File not found: " + file);
          final var existing = findOpenByFile(file);
          if (existing != null) {
            return Json.obj("project", projectRef(existing, false), "alreadyOpen", true,
                "reloaded", false, "dirty", existing.isFileDirty(),
                "note", "File was already open; returned the existing project unchanged. Use "
                    + "reload_project to re-read it from disk.");
          }
          final var answer = autosaveAnswer(c, file);
          final var usesAutosave = answer == 0 && Loader.findAutosaveFile(file).isPresent();
          final var res = openWithoutDialogs(null, file, answer);
          final var out = Json.obj("project", projectRef(res.project(), false),
              "alreadyOpen", false, "loadedAutosave", usesAutosave);
          if (!res.messages().isEmpty()) out.put("messages", res.messages());
          return out;
        }));

    add("save_project",
        "Save the project. Without 'path' saves to its existing file (fails for unsaved files).",
        schema("project", null, "path", str("Optional absolute path to save as (.circ).")), w,
        c -> onEdt(() -> {
          final var proj = project(c);
          var path = optString(c.a, "path");
          File file;
          if (path != null) {
            if (!path.toLowerCase(Locale.ROOT).endsWith(".circ")) path += ".circ";
            file = new File(path);
          } else {
            file = proj.getLogisimFile().getLoader().getMainFile();
            if (file == null) {
              throw new ToolException("Project has never been saved; provide a 'path'.");
            }
          }
          if (!ProjectActions.doSave(proj, file)) throw new ToolException("Save failed.");
          return Json.obj("saved", file.getAbsolutePath());
        }));

    add("close_project",
        "Close a project window. Refuses if the project has unsaved changes unless "
            + "discard_changes=true. Closing the last window opens an empty one instead of "
            + "quitting Logisim.",
        schema("project", null,
            "discard_changes", bool("Close even if there are unsaved changes (they are lost).")),
        d, c -> onEdt(() -> closeProject(c)));

    add("reload_project",
        "Re-read the project's .circ file from disk into the same window (same project id). "
            + "Unsaved edits, undo history and live simulation state (including RAM contents) "
            + "are lost, and component ids are reassigned. Refuses if the project has unsaved "
            + "changes unless discard_changes=true.",
        schema("project", null,
            "discard_changes", bool("Reload even if there are unsaved changes (they are lost)."),
            "autosave", AUTOSAVE),
        d, c -> onEdt(() -> reloadProject(c)));

    add("get_project_xml",
        "Return the project in Logisim's native .circ XML format (what would be saved to disk).",
        schema("project", null), r,
        c -> onEdt(() -> {
          final var proj = project(c);
          final var out = new ByteArrayOutputStream();
          final var file = proj.getLogisimFile();
          file.write(out, file.getLoader());
          return out.toString(StandardCharsets.UTF_8);
        }));

    add("list_libraries",
        "List component libraries and the component types each provides (use these names in "
            + "add_component). Project circuits appear under the project's own name and can be "
            + "placed as subcircuits.",
        schema("project", null), r, c -> onEdt(() -> listLibraries(project(c))));

    add("describe_component",
        "Describe a component type: its attributes, their default values and allowed options.",
        schema("project", null, "type!", str("Component type name, e.g. 'AND Gate', 'Pin'."),
            "library", str("Optional library name to disambiguate.")),
        r,
        c -> onEdt(() -> {
          final var tool = findTool(project(c), reqString(c.a, "type"), optString(c.a, "library"));
          final var factory = tool.getFactory();
          final var attrs = factory.createAttributeSet();
          return Json.obj("type", factory.getName(), "displayName", factory.getDisplayName(),
              "attributes", describeAttributes(attrs, true));
        }));

    // ---------------------------------------------------------------- circuits
    add("create_circuit", "Add a new, empty circuit to the project and show it.",
        schema("project", null, "name!", str("Name of the new circuit.")), w,
        c -> onEdt(() -> {
          final var proj = project(c);
          final var name = reqString(c.a, "name");
          validateCircuitName(proj, null, name);
          final var circ = new Circuit(name, proj.getLogisimFile(), proj);
          proj.doAction(LogisimFileActions.addCircuit(circ));
          proj.setCurrentCircuit(circ);
          return Json.obj("created", name);
        }));

    add("delete_circuit",
        "Remove a circuit from the project (undoable). Fails if it is the only circuit or is "
            + "used as a subcircuit somewhere.",
        schema("project", null, "circuit!", str("Name of the circuit to delete.")), d,
        c -> onEdt(() -> deleteCircuit(c)));

    add("rename_circuit",
        "Rename a circuit (undoable). Subcircuit instances follow the new name.",
        schema("project", null, "circuit!", str("Current circuit name."),
            "new_name!", str("New circuit name.")), w,
        c -> onEdt(() -> renameCircuit(c)));

    add("show_circuit", "Switch the project window to display the given circuit.",
        schema("project", null, "circuit!", CIRCUIT), w,
        c -> onEdt(() -> {
          final var proj = project(c);
          proj.setCurrentCircuit(circuit(proj, c.a));
          return Json.obj("shown", proj.getCurrentCircuit().getName());
        }));

    add("set_main_circuit", "Mark a circuit as the project's main (top-level) circuit.",
        schema("project", null, "circuit!", CIRCUIT), w,
        c -> onEdt(() -> {
          final var proj = project(c);
          final var circ = circuit(proj, c.a);
          proj.doAction(LogisimFileActions.setMainCircuit(circ));
          return Json.obj("main", circ.getName());
        }));

    add("get_circuit",
        "Describe a circuit: every component (stable id, type, location, attributes, ports "
            + "with absolute coordinates, bit widths and direction) and every wire segment.",
        schema("project", null, "circuit", CIRCUIT,
            "include_attributes", bool("Include full attribute lists (default true).")),
        r,
        c -> onEdt(() -> {
          final var proj = project(c);
          return describeCircuit(circuit(proj, c.a), optBool(c.a, "include_attributes", true));
        }));

    add("diff_circuit",
        "Report what changed in a circuit since the project was last saved (compared with the "
            + "file on disk): components added/removed/moved, attribute changes, wires "
            + "added/removed. Note: Logisim merges/splits collinear wires automatically, which "
            + "can show up as wire changes.",
        schema("project", null, "circuit", CIRCUIT), r, c -> onEdt(() -> diffCircuit(c)));

    add("check_circuit",
        "Validate a circuit: width mismatches, output pins showing error/unknown values (live "
            + "simulation), unconnected component ports, dangling wire ends, ports lying on a "
            + "wire's interior, overlapping components, and wire crossings without a junction "
            + "(possible mistakes).",
        schema("project", null, "circuit", CIRCUIT), r,
        c -> onEdt(() -> {
          final var proj = project(c);
          final var circ = circuit(proj, c.a);
          return McpInspect.check(circ, proj.getCircuitState(circ), comp -> idOf(circ, comp));
        }));

    // ---------------------------------------------------------------- editing
    add("add_component",
        "Place a component. Returns its stable id and port coordinates. Locations snap to the "
            + "10px grid.",
        schema("project", null, "circuit", CIRCUIT,
            "type!", str("Component type name from list_libraries, e.g. 'AND Gate', 'Pin', "
                + "'Clock', 'RAM', or the name of another circuit to use it as a subcircuit."),
            "library", str("Optional library name to disambiguate."),
            "x!", integer("X coordinate of the component's anchor."),
            "y!", integer("Y coordinate of the component's anchor."),
            "attributes", anyObj("Attribute name -> value (as strings or numbers), e.g. "
                + "{\"facing\":\"west\",\"width\":8,\"label\":\"A\",\"type\":\"output\"}.")),
        w, c -> onEdt(() -> addComponent(c)));

    add("add_wires",
        "Add wire segments. Each segment {x1,y1,x2,y2}; non-orthogonal segments are routed as "
            + "an L (horizontal first). Wires connect where endpoints touch ports or wires. "
            + "Returns 'warnings' for segments that pass over ports/wire ends (they connect "
            + "there), create T-junctions, overlap or cross existing wires, or dangle.",
        schema("project", null, "circuit", CIRCUIT, "wires!", wireArray("Segments to add.")),
        w, c -> onEdt(() -> addWires(c)));

    add("connect",
        "Wire one component port to another with an automatically routed orthogonal path. "
            + "Returns 'warnings' if the route touches anything other than the two ports.",
        schema("project", null, "circuit", CIRCUIT, "from!", port(), "to!", port(),
            "via_x", integer("Optional x of the vertical jog (default: midway).")),
        w, c -> onEdt(() -> connect(c)));

    add("set_attributes",
        "Change attributes of an existing component through the same undoable path as the "
            + "Properties panel (live RAM contents are preserved).",
        schema("project", null, "circuit", CIRCUIT, "component!", COMPONENT,
            "attributes!", anyObj("Attribute name -> new value.")),
        w, c -> onEdt(() -> setAttributes(c)));

    add("delete",
        "Delete components (by id) and/or wire segments (by exact endpoints).",
        schema("project", null, "circuit", CIRCUIT,
            "components", Json.obj("type", "array", "items", COMPONENT),
            "wires", wireArray("Wire segments to delete (exact endpoints).")),
        d, c -> onEdt(() -> delete(c)));

    add("move_component",
        "Move a component to a new anchor location (wires are not moved). The component keeps "
            + "its id, attributes and simulation state (e.g. RAM contents).",
        schema("project", null, "circuit", CIRCUIT, "component!", COMPONENT,
            "x!", integer("new x"), "y!", integer("new y")),
        w, c -> onEdt(() -> move(c)));

    add("undo", "Undo the last edit in the project.", schema("project", null), w,
        c -> onEdt(() -> {
          project(c).undoAction();
          return Json.obj("undone", true);
        }));

    add("redo", "Redo the last undone edit in the project.", schema("project", null), w,
        c -> onEdt(() -> {
          project(c).redoAction();
          return Json.obj("redone", true);
        }));

    // ---------------------------------------------------------------- simulation
    add("simulate",
        "Deterministically evaluate a circuit in a fresh, ISOLATED simulation: drive the given "
            + "input pins, propagate, and return every pin's value. Read-only: it never touches "
            + "the GUI's live simulation, its RAM contents, or the project. Values may be "
            + "numbers, '0b1010', '0x1F', or 'x' for unknown.",
        schema("project", null, "circuit", CIRCUIT,
            "inputs", anyObj("Input pin label (or component id) -> value. Unset inputs are 0.")),
        r, c -> onEdt(() -> simulateFresh(c)));

    add("truth_table",
        "Compute the full truth table of a combinational circuit over its input pins, in "
            + "isolated simulations (does not touch the GUI state).",
        schema("project", null, "circuit", CIRCUIT,
            "max_input_bits", integer("Safety limit on total input bits (default 10, max 16).")),
        r, c -> onEdt(() -> truthTable(c)));

    add("run_test_vectors",
        "Run Logisim's test-vector checker on a circuit (same semantics as the command line "
            + "'-w / --test-vector <circuit> <file>' / Simulate > Test Vector) in an isolated "
            + "simulation, and return per-row pass/fail with expected vs. actual values.",
        schema("project", null, "circuit", CIRCUIT,
            "vectors!", str("Test vector text (header line of pin names, then rows), or an "
                + "absolute path to a test vector file."),
            "max_rows", integer("Max rows to include in the report (default 200); failures "
                + "are listed first.")),
        r, c -> onEdt(() -> runTestVectors(c)));

    add("poke_inputs",
        "Set input pins in the LIVE simulation shown in the GUI and wait for propagation. "
            + "Returns all pin values afterwards.",
        schema("project", null, "circuit", CIRCUIT,
            "inputs!", anyObj("Input pin label (or component id) -> value.")),
        w, this::pokeLive);

    add("read_live_values", "Read every pin's current value in the LIVE GUI simulation.",
        schema("project", null, "circuit", CIRCUIT), r,
        c -> onEdt(() -> {
          final var proj = project(c);
          final var circ = circuit(proj, c.a);
          return Json.obj("circuit", circ.getName(),
              "pins", readPins(proj.getCircuitState(circ), circ));
        }));

    add("tick_clock", "Advance the live simulation's clocks by a number of ticks (half-cycles).",
        schema("project", null, "count", integer("Number of ticks (default 1).")), w,
        c -> {
          final var proj = onEdt(() -> project(c));
          final var count = (int) optLong(c.a, "count", 1);
          awaitPropagation(proj.getSimulator(), () -> proj.getSimulator().tick(count));
          return onEdt(() -> {
            final var circ = proj.getCurrentCircuit();
            return Json.obj("circuit", circ.getName(),
                "pins", readPins(proj.getCircuitState(circ), circ));
          });
        });

    add("reset_simulation", "Reset the live simulation to its initial state (clears RAM).",
        schema("project", null), w,
        c -> {
          final var proj = onEdt(() -> project(c));
          awaitPropagation(proj.getSimulator(), () -> proj.getSimulator().reset());
          return Json.obj("reset", true);
        });

    // ---------------------------------------------------------------- memory
    add("read_memory",
        "Read RAM/ROM contents as hex words. RAM: the live contents in the circuit's GUI "
            + "simulation. ROM: its saved 'contents' attribute.",
        schema("project", null, "circuit", CIRCUIT, "component!", COMPONENT,
            "start", integer("First address (default 0)."),
            "count", integer("Number of words (default 64, max 4096).")),
        r, c -> onEdt(() -> readMemory(c)));

    add("write_memory",
        "Write words into a RAM (live simulation contents; not undoable and not saved with the "
            + "project) or ROM (its 'contents' attribute; undoable, saved with the project).",
        schema("project", null, "circuit", CIRCUIT, "component!", COMPONENT,
            "address!", integer("First address to write."),
            "values!", Json.obj("type", "array", "description",
                "Words: numbers (decimal) or strings (hex like read_memory output, or 0x../0b..).",
                "items", Json.obj("type", List.of("integer", "string")))),
        w, c -> onEdt(() -> writeMemory(c)));

    add("export_memory",
        "Save RAM/ROM contents to a file in Logisim's 'v3.0 hex words addressed' format "
            + "(loadable via the memory's Load Image menu or import_memory).",
        schema("project", null, "circuit", CIRCUIT, "component!", COMPONENT,
            "path!", str("Absolute path of the file to write."),
            "overwrite", bool("Replace an existing file (default false).")),
        w, c -> onEdt(() -> exportMemory(c)));

    add("import_memory",
        "Load a 'v3.0 hex words' file (addressed or plain) into a RAM (live) or ROM "
            + "(undoable), replacing the whole contents.",
        schema("project", null, "circuit", CIRCUIT, "component!", COMPONENT,
            "path!", str("Absolute path of the file to read.")),
        w, c -> onEdt(() -> importMemory(c)));

    add("render_circuit", "Render a circuit (with live signal colors) as a PNG image.",
        schema("project", null, "circuit", CIRCUIT,
            "scale", num("Zoom factor, default 1.5 (0.25-4).")),
        r, c -> onEdt(() -> render(c)));
  }

  // =================================================================== project / circuit lookup

  private Project activeProjectOrNull() {
    final var open = reg.openProjects();
    if (open.isEmpty()) return null;
    for (final var p : open) {
      final var f = p.getFrame();
      if (f != null && f.isActive()) return p;
    }
    final var top = Projects.getTopFrame();
    for (final var p : open) {
      if (top != null && p.getFrame() == top) return p;
    }
    return open.get(open.size() - 1);
  }

  Map<String, Object> projectRef(Project proj, boolean defaulted) {
    final var ref = Json.obj("id", reg.projectId(proj), "name", proj.getLogisimFile().getName());
    final var f = proj.getLogisimFile().getLoader() == null ? null
        : proj.getLogisimFile().getLoader().getMainFile();
    ref.put("file", f == null ? null : f.getAbsolutePath());
    if (defaulted) ref.put("defaulted", "No 'project' given; used the active window.");
    return ref;
  }

  private static String describeForError(McpRegistry reg, Project p) {
    final var f = p.getLogisimFile().getLoader() == null ? null
        : p.getLogisimFile().getLoader().getMainFile();
    return reg.projectId(p) + " ('" + p.getLogisimFile().getName() + "'"
        + (f == null ? ", unsaved" : ", " + f.getAbsolutePath()) + ")";
  }

  private Project findOpenByFile(File file) {
    final var want = canonical(file);
    for (final var p : reg.openProjects()) {
      final var loader = p.getLogisimFile().getLoader();
      final var f = loader == null ? null : loader.getMainFile();
      if (f != null && canonical(f).equals(want)) return p;
    }
    return null;
  }

  private static File canonical(File f) {
    try {
      return f.getCanonicalFile();
    } catch (IOException e) {
      return f.getAbsoluteFile();
    }
  }

  /** Resolves the 'project' argument following the targeting rules in INSTRUCTIONS. */
  Project project(Call c) throws ToolException {
    final var key = c.a.get("project");
    if (key == null || (key instanceof String s && s.isBlank())) {
      if (!c.tool.readOnly()) {
        throw new ToolException("'project' is required for " + c.tool.name + ": edits never "
            + "default to the active window. Call list_projects and pass the project id "
            + "(e.g. \"p1\"). Open projects: " + openList());
      }
      final var p = activeProjectOrNull();
      if (p == null) throw new ToolException("No project is open. Use new_project first.");
      c.project = p;
      c.defaulted = true;
      return p;
    }
    final var p = resolveProject(key);
    c.project = p;
    return p;
  }

  private String openList() {
    final var names = new ArrayList<String>();
    for (final var p : reg.openProjects()) names.add(describeForError(reg, p));
    return names.isEmpty() ? "(none)" : String.join(", ", names);
  }

  Project resolveProject(Object key) throws ToolException {
    final var open = reg.openProjects();
    if (open.isEmpty()) throw new ToolException("No project is open. Use new_project first.");
    if (key instanceof Number) {
      throw new ToolException("Project indices are not accepted (they shift when windows "
          + "close). Use the project id from list_projects. Open projects: " + openList());
    }
    final var s = key.toString().trim();
    final var byId = reg.projectById(s.toLowerCase(Locale.ROOT));
    if (byId != null) return byId;
    final var candidates = new ArrayList<Project>();
    final var asFile = new File(s);
    if (asFile.isAbsolute()) {
      final var p = findOpenByFile(asFile);
      if (p != null) return p;
    }
    final var bare = s.toLowerCase(Locale.ROOT).endsWith(".circ") ? s.substring(0, s.length() - 5)
        : s;
    for (final var p : open) {
      if (p.getLogisimFile().getName().equalsIgnoreCase(bare)) candidates.add(p);
    }
    if (candidates.size() == 1) return candidates.get(0);
    if (candidates.size() > 1) {
      final var list = new ArrayList<String>();
      for (final var p : candidates) list.add(describeForError(reg, p));
      throw new ToolException("Project name '" + s + "' is ambiguous; " + candidates.size()
          + " open projects share it: " + String.join(", ", list) + ". Use the project id.");
    }
    throw new ToolException("No open project '" + s + "'. Open projects: " + openList());
  }

  private static Circuit circuit(Project proj, Map<?, ?> a) throws ToolException {
    final var name = optString(a, "circuit");
    if (name == null) {
      final var cur = proj.getCurrentCircuit();
      if (cur == null) throw new ToolException("No circuit is currently shown; pass 'circuit'.");
      return cur;
    }
    final var circ = proj.getLogisimFile().getCircuit(name);
    if (circ == null) {
      for (final var c : proj.getLogisimFile().getCircuits()) {
        if (c.getName().equalsIgnoreCase(name)) return c;
      }
      final var names = new ArrayList<String>();
      for (final var c : proj.getLogisimFile().getCircuits()) names.add(c.getName());
      throw new ToolException("No circuit named '" + name + "'. Circuits: " + names);
    }
    return circ;
  }

  private Object listProjects() {
    final var active = activeProjectOrNull();
    final var open = reg.openProjects();
    final var nameCount = new LinkedHashMap<String, Integer>();
    for (final var p : open) {
      nameCount.merge(p.getLogisimFile().getName().toLowerCase(Locale.ROOT), 1, Integer::sum);
    }
    final var list = new ArrayList<Object>();
    for (final var p : open) {
      final var file = p.getLogisimFile();
      final var circuits = new ArrayList<Object>();
      for (final var c : file.getCircuits()) circuits.add(c.getName());
      final var main = file.getMainCircuit();
      final var cur = p.getCurrentCircuit();
      final var path = file.getLoader() == null ? null : file.getLoader().getMainFile();
      final var entry = Json.obj(
          "id", reg.projectId(p),
          "name", file.getName(),
          "active", p == active,
          "file", path == null ? null : path.getAbsolutePath(),
          "dirty", p.isFileDirty(),
          "mainCircuit", main == null ? null : main.getName(),
          "currentCircuit", cur == null ? null : cur.getName(),
          "circuits", circuits);
      if (nameCount.get(file.getName().toLowerCase(Locale.ROOT)) > 1) {
        entry.put("nameIsAmbiguous", true);
      }
      list.add(entry);
    }
    return Json.obj("projects", list,
        "note", "Pass the 'id' as 'project'. Tools that change anything require it.");
  }

  private Object closeProject(Call c) throws Exception {
    final var proj = project(c);
    final var discard = optBool(c.a, "discard_changes", false);
    final var dirty = proj.isFileDirty();
    final var ref = projectRef(proj, false);
    if (dirty && !discard) {
      throw new ToolException("Project " + describeForError(reg, proj) + " has unsaved changes. "
          + "Save it with save_project, or pass discard_changes=true to close and lose them.");
    }
    final var out = Json.obj("closed", ref, "discardedChanges", dirty);
    final var frame = proj.getFrame();
    if (frame != null) {
      if (Projects.getOpenProjects().size() <= 1) {
        // Mirror File > Close: keep Logisim running by opening an empty window first.
        out.put("newProject", projectRef(ProjectActions.doNew(proj), false));
      }
      if (dirty) proj.setFileAsClean();
      proj.getLogisimFile().stopAutosaveThread(true);
      frame.dispose();
    }
    reg.forget(proj);
    return out;
  }

  private Object reloadProject(Call c) throws Exception {
    final var proj = project(c);
    final var discard = optBool(c.a, "discard_changes", false);
    final var loader = proj.getLogisimFile().getLoader();
    final var file = loader == null ? null : loader.getMainFile();
    final var dirty = proj.isFileDirty();
    if (dirty && !discard) {
      throw new ToolException("Project " + describeForError(reg, proj) + " has unsaved changes. "
          + "Save it with save_project, or pass discard_changes=true to reload and lose them.");
    }
    if (file == null) throw new ToolException("Project has never been saved; nothing to reload.");
    if (!file.isFile()) throw new ToolException("File no longer exists: " + file);
    if (proj.getFrame() == null) throw new ToolException("Project has no window to reload into.");
    final var answer = autosaveAnswer(c, file);
    final var usesAutosave = answer == 0 && Loader.findAutosaveFile(file).isPresent();
    // Loads first and only then replaces the project's contents: a failed reload changes nothing.
    final var res = openWithoutDialogs(proj, file, answer);
    final var out = Json.obj("reloaded", projectRef(res.project(), false),
        "discardedChanges", dirty, "loadedAutosave", usesAutosave,
        "note", "Component ids were reassigned; call get_circuit again.");
    if (!res.messages().isEmpty()) out.put("messages", res.messages());
    return out;
  }

  private static final Map<String, Object> AUTOSAVE =
      Json.obj("type", "string", "enum", List.of("load", "ignore"), "description",
          "Only needed when Logisim has an autosave of this file from an earlier unsaved "
              + "session: 'load' opens the autosave (Logisim's 'Load' choice); 'ignore' opens "
              + "the saved file and leaves the autosave file untouched. Without it, such a "
              + "file is refused with an explanation instead of showing Logisim's prompt.");

  /** Decides the autosave question up front, since Logisim would otherwise ask in a dialog. */
  private static int autosaveAnswer(Call c, File file) throws ToolException {
    final var choice = optString(c.a, "autosave");
    final var autosave = Loader.findAutosaveFile(file);
    if (choice == null) {
      if (autosave.isPresent()) {
        throw new ToolException("An autosave of '" + file.getName() + "' exists ("
            + autosave.get().getAbsolutePath() + "), probably unsaved work from an earlier "
            + "session. Pass autosave=\"load\" to open it, or autosave=\"ignore\" to open the "
            + "saved file and leave the autosave in place.");
      }
      return 1;
    }
    return switch (choice.toLowerCase(Locale.ROOT)) {
      case "load" -> 0;
      // Any answer other than load(0)/discard(1)/closed(-1) keeps the saved file and the
      // autosave; the MCP never deletes the user's autosave.
      case "ignore" -> 2;
      default -> throw new ToolException("'autosave' must be \"load\" or \"ignore\".");
    };
  }

  /** Opens/reloads a file without any modal dialog; load problems become tool errors. */
  private static ProjectActions.OpenResult openWithoutDialogs(Project reuse, File file,
      int autosaveAnswer) throws ToolException {
    try {
      return ProjectActions.doOpenNonInteractive(reuse, file, autosaveAnswer);
    } catch (IOException e) {
      throw new ToolException("Could not open " + file + ":\n" + e.getMessage()
          + (reuse == null ? "" : "\nThe project was left unchanged."));
    }
  }

  // =================================================================== circuit management

  private static void validateCircuitName(Project proj, Circuit self, String name)
      throws ToolException {
    if (name.isBlank()) throw new ToolException("Circuit name must not be empty.");
    for (final var other : proj.getLogisimFile().getCircuits()) {
      if (other != self && other.getName().equalsIgnoreCase(name)) {
        throw new ToolException("A circuit named '" + other.getName() + "' already exists.");
      }
    }
    if (!SyntaxChecker.isVariableNameAcceptable(name, AppPreferences.HdlType.get(), false)) {
      final var msg = SyntaxChecker.getErrorMessage(name, AppPreferences.HdlType.get());
      throw new ToolException("Invalid circuit name '" + name + "'"
          + (msg == null ? "." : ": " + msg.replace('\n', ' ').trim()));
    }
    if (self != null) {
      for (final var comp : self.getNonWires()) {
        if (comp.getFactory() instanceof Pin) {
          final var label = comp.getAttributeSet().getValue(StdAttr.LABEL);
          if (label != null && !label.isEmpty()
              && SyntaxChecker.namesEqualForCurrentHdl(label, name)) {
            throw new ToolException("Circuit name '" + name + "' equals the label of one of its "
                + "pins; Logisim does not allow that.");
          }
        }
      }
    }
  }

  private Object deleteCircuit(Call c) throws Exception {
    final var proj = project(c);
    final var circ = circuit(proj, c.a);
    final var file = proj.getLogisimFile();
    if (file.getCircuits().size() <= 1) {
      throw new ToolException("'" + circ.getName() + "' is the only circuit in the project and "
          + "cannot be deleted.");
    }
    final var users = new LinkedHashSet<String>();
    for (final var other : file.getCircuits()) {
      if (other == circ) continue;
      for (final var comp : other.getNonWires()) {
        if (comp.getFactory() == circ.getSubcircuitFactory()) users.add(other.getName());
      }
    }
    if (!users.isEmpty() || !proj.getDependencies().canRemove(circ)) {
      throw new ToolException("'" + circ.getName() + "' is used as a subcircuit"
          + (users.isEmpty() ? "" : " in " + users) + "; delete those instances first.");
    }
    final var wasMain = file.getMainCircuit() == circ;
    proj.doAction(LogisimFileActions.removeCircuit(circ));
    final var out = Json.obj("deleted", circ.getName());
    if (wasMain && file.getMainCircuit() != null) {
      out.put("newMainCircuit", file.getMainCircuit().getName());
    }
    return out;
  }

  private Object renameCircuit(Call c) throws Exception {
    final var proj = project(c);
    final var circ = circuit(proj, c.a);
    final var newName = reqString(c.a, "new_name").trim();
    final var oldName = circ.getName();
    if (newName.equals(oldName)) return Json.obj("renamed", false, "name", oldName);
    validateCircuitName(proj, circ, newName);
    final var xn = new CircuitMutation(circ);
    xn.setForCircuit(CircuitAttributes.NAME_ATTR, newName);
    proj.doAction(xn.toAction(StringUtil.constantGetter("Rename circuit")));
    if (!newName.equals(circ.getName())) {
      throw new ToolException("Logisim rejected the name '" + newName + "'.");
    }
    return Json.obj("renamed", true, "from", oldName, "to", newName);
  }

  // =================================================================== libraries / factories

  private static void collectLibraries(Library lib, String prefix, List<Object> out) {
    final var name = prefix.isEmpty() ? lib.getName() : prefix + "/" + lib.getName();
    final var comps = new ArrayList<Object>();
    for (final var t : lib.getTools()) {
      if (t instanceof AddTool at) comps.add(at.getName());
    }
    if (!comps.isEmpty()) {
      out.add(Json.obj("library", name, "displayName", lib.getDisplayName(),
          "components", comps));
    }
    for (final var sub : lib.getLibraries()) collectLibraries(sub, name, out);
  }

  private static Object listLibraries(Project proj) {
    final var out = new ArrayList<Object>();
    final var file = proj.getLogisimFile();
    final var own = new ArrayList<Object>();
    for (final var t : file.getTools()) own.add(t.getName());
    out.add(Json.obj("library", file.getName(), "displayName", "(this project's circuits)",
        "components", own));
    for (final var lib : file.getLibraries()) collectLibraries(lib, "", out);
    return Json.obj("libraries", out);
  }

  private static void findTools(Library lib, String libPath, String type, String libFilter,
      List<AddTool> out) {
    final var path = libPath.isEmpty() ? lib.getName() : libPath + "/" + lib.getName();
    final var libMatches = libFilter == null
        || path.equalsIgnoreCase(libFilter) || lib.getName().equalsIgnoreCase(libFilter)
        || lib.getDisplayName().equalsIgnoreCase(libFilter);
    if (libMatches) {
      for (final var t : lib.getTools()) {
        if (t instanceof AddTool at
            && (at.getName().equalsIgnoreCase(type) || at.getDisplayName().equalsIgnoreCase(type))) {
          out.add(at);
        }
      }
    }
    for (final var sub : lib.getLibraries()) findTools(sub, path, type, libFilter, out);
  }

  private static AddTool findTool(Project proj, String type, String libFilter)
      throws ToolException {
    final var found = new ArrayList<AddTool>();
    final var file = proj.getLogisimFile();
    if (libFilter == null || libFilter.equalsIgnoreCase(file.getName())) {
      for (final var t : file.getTools()) {
        if (t.getName().equalsIgnoreCase(type)) found.add(t);
      }
    }
    for (final var lib : file.getLibraries()) findTools(lib, "", type, libFilter, found);
    if (found.isEmpty()) {
      throw new ToolException("Unknown component type '" + type + "'. See list_libraries.");
    }
    return found.get(0);
  }

  // =================================================================== attributes

  @SuppressWarnings("unchecked")
  private static <V> String fmt(Attribute<V> attr, Object value) {
    if (value == null) return null;
    try {
      return attr.toStandardString((V) value);
    } catch (RuntimeException e) {
      return String.valueOf(value);
    }
  }

  private static List<String> optionsOf(Attribute<?> attr, Object value) {
    try {
      @SuppressWarnings({"unchecked", "rawtypes"})
      final var editor = ((Attribute) attr).getCellEditor((java.awt.Window) null, value);
      if (editor instanceof JComboBox<?> combo && combo.getItemCount() <= 256) {
        final var opts = new ArrayList<String>();
        for (var i = 0; i < combo.getItemCount(); i++) opts.add(fmt(attr, combo.getItemAt(i)));
        return opts;
      }
    } catch (RuntimeException ignored) {
      // attribute has no simple option list
    }
    return null;
  }

  /** Attributes whose cell editor opens a window instead of returning a widget. */
  private static boolean hasDialogEditor(Attribute<?> attr) {
    return "contents".equals(attr.getName());
  }

  private static Map<String, Object> describeAttributes(AttributeSet attrs, boolean withOptions) {
    final var out = new LinkedHashMap<String, Object>();
    for (final var attr : attrs.getAttributes()) {
      if (attr.isHidden()) continue;
      final var value = attrs.getValue(attr);
      if (!withOptions) {
        out.put(attr.getName(), shortAttr(attr, value));
        continue;
      }
      final var d = Json.obj("value", shortAttr(attr, value), "displayName",
          attr.getDisplayName());
      if (attrs.isReadOnly(attr)) d.put("readOnly", true);
      final var opts = hasDialogEditor(attr) ? null : optionsOf(attr, value);
      if (opts != null) d.put("options", opts);
      out.put(attr.getName(), d);
    }
    return out;
  }

  /** Formats an attribute value, abbreviating bulky ones such as ROM contents. */
  private static String shortAttr(Attribute<?> attr, Object value) {
    final var s = fmt(attr, value);
    if (s != null && s.length() > 200) {
      return s.substring(0, 60).replace('\n', ' ') + "... (" + s.length()
          + " chars; use read_memory for ROM contents)";
    }
    return s;
  }

  private static Attribute<?> findAttribute(AttributeSet attrs, String name) {
    for (final var attr : attrs.getAttributes()) {
      if (attr.getName().equalsIgnoreCase(name)) return attr;
    }
    for (final var attr : attrs.getAttributes()) {
      if (attr.getDisplayName().equalsIgnoreCase(name)) return attr;
    }
    return null;
  }

  private static String attrText(Object v) {
    if (v instanceof Double d && d == Math.rint(d)) return Long.toString(d.longValue());
    return String.valueOf(v);
  }

  /** Parses attribute values; returns attr -> parsed value pairs, validating everything first. */
  private static Map<Attribute<?>, Object> parseAttributes(AttributeSet attrs, Map<?, ?> given)
      throws ToolException {
    final var out = new LinkedHashMap<Attribute<?>, Object>();
    if (given == null) return out;
    for (final var e : given.entrySet()) {
      final var name = String.valueOf(e.getKey());
      final var attr = findAttribute(attrs, name);
      if (attr == null) {
        final var known = new ArrayList<String>();
        for (final var at : attrs.getAttributes()) if (!at.isHidden()) known.add(at.getName());
        throw new ToolException("Unknown attribute '" + name + "'. Known: " + known);
      }
      if (attrs.isReadOnly(attr)) {
        throw new ToolException("Attribute '" + attr.getName() + "' is read-only.");
      }
      final var text = attrText(e.getValue());
      final Object parsed;
      try {
        parsed = attr.parse(text);
      } catch (RuntimeException ex) {
        final var opts = hasDialogEditor(attr) ? null : optionsOf(attr, attrs.getValue(attr));
        throw new ToolException("Bad value '" + text + "' for attribute '" + attr.getName() + "'"
            + (opts == null ? "" : ". Options: " + opts));
      }
      if (parsed == null) {
        throw new ToolException("Bad value '" + text + "' for attribute '" + attr.getName()
            + "'");
      }
      out.put(attr, parsed);
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static <V> void applyAttr(AttributeSet attrs, Attribute<V> attr, Object value) {
    attrs.setValue(attr, (V) value);
  }

  // =================================================================== circuit description

  /** Stable id of a component in a circuit. */
  String idOf(Circuit circ, Component c) {
    return reg.componentId(circ, c);
  }

  /**
   * Resolves a component reference. Accepts, in order: a stable id ("RAM#1"), the legacy
   * location alias ("RAM@450,190", matched against each component's ANCHOR location exactly as
   * get_circuit reports it), or a unique label.
   */
  Component findComponent(Circuit circ, String ref) throws ToolException {
    final var key = ref.trim();
    final var byId = reg.componentById(circ, key);
    if (byId != null) return byId;
    final var at = key.lastIndexOf('@');
    if (at > 0) {
      final var type = key.substring(0, at).trim();
      final var xy = key.substring(at + 1).split(",");
      if (xy.length == 2) {
        try {
          final var x = Integer.parseInt(xy[0].trim());
          final var y = Integer.parseInt(xy[1].trim());
          Component loose = null;
          for (final var c : circ.getNonWires()) {
            final var loc = c.getLocation();
            if (loc.getX() != x || loc.getY() != y) continue;
            final var f = c.getFactory();
            if (f.getName().equals(type)) return ensureId(circ, c);
            if (f.getName().equalsIgnoreCase(type) || f.getDisplayName().equalsIgnoreCase(type)) {
              loose = c;
            }
          }
          if (loose != null) return ensureId(circ, loose);
        } catch (NumberFormatException ignored) {
          // not a location alias; try labels
        }
      }
    }
    final var byLabel = new ArrayList<Component>();
    for (final var c : circ.getNonWires()) {
      final var attrs = c.getAttributeSet();
      if (attrs.containsAttribute(StdAttr.LABEL) && key.equals(attrs.getValue(StdAttr.LABEL))) {
        byLabel.add(c);
      }
    }
    if (byLabel.size() == 1) return ensureId(circ, byLabel.get(0));
    if (byLabel.size() > 1) {
      final var ids = new ArrayList<String>();
      for (final var c : byLabel) ids.add(idOf(circ, c));
      throw new ToolException("Label '" + key + "' is used by several components " + ids
          + " in circuit '" + circ.getName() + "'; use an id.");
    }
    throw new ToolException("No component '" + ref + "' in circuit '" + circ.getName()
        + "'. Existing components: " + existingIds(circ));
  }

  private Component ensureId(Circuit circ, Component c) {
    idOf(circ, c);
    return c;
  }

  private String existingIds(Circuit circ) {
    final var comps = new ArrayList<>(circ.getNonWires());
    if (comps.isEmpty()) return "(none)";
    comps.sort(Comparator.comparingInt((Component c) -> c.getLocation().getY())
        .thenComparingInt(c -> c.getLocation().getX()));
    final var parts = new ArrayList<String>();
    for (final var c : comps) {
      if (parts.size() >= 60) {
        parts.add("... (" + (comps.size() - 60) + " more; see get_circuit)");
        break;
      }
      var s = idOf(circ, c) + " (" + McpRegistry.locationAlias(c);
      final var attrs = c.getAttributeSet();
      if (attrs.containsAttribute(StdAttr.LABEL)) {
        final var label = attrs.getValue(StdAttr.LABEL);
        if (label != null && !label.isEmpty()) s += ", label '" + label + "'";
      }
      parts.add(s + ")");
    }
    return String.join(", ", parts);
  }

  private Map<String, Object> describeComponent(Circuit circ, Component c, boolean withAttrs) {
    final var loc = c.getLocation();
    final var bds = c.getBounds();
    final var d = Json.obj(
        "id", idOf(circ, c),
        "alias", McpRegistry.locationAlias(c),
        "type", c.getFactory().getName(),
        "x", loc.getX(),
        "y", loc.getY(),
        "bounds", Json.obj("x", bds.getX(), "y", bds.getY(),
            "width", bds.getWidth(), "height", bds.getHeight()));
    final var attrs = c.getAttributeSet();
    if (attrs.containsAttribute(StdAttr.LABEL)) {
      final var label = attrs.getValue(StdAttr.LABEL);
      if (label != null && !label.isEmpty()) d.put("label", label);
    }
    if (c.getFactory() instanceof Pin) {
      d.put("pinType", Pin.FACTORY.isInputPin(Instance.getInstanceFor(c)) ? "input" : "output");
    }
    final var ports = new ArrayList<Object>();
    final var ends = c.getEnds();
    for (var i = 0; i < ends.size(); i++) {
      final var e = ends.get(i);
      ports.add(Json.obj("index", i, "x", e.getLocation().getX(), "y", e.getLocation().getY(),
          "width", e.getWidth().getWidth(), "direction", direction(e)));
    }
    d.put("ports", ports);
    if (withAttrs) d.put("attributes", describeAttributes(attrs, false));
    return d;
  }

  static String direction(EndData e) {
    return switch (e.getType()) {
      case EndData.INPUT_ONLY -> "input";
      case EndData.OUTPUT_ONLY -> "output";
      default -> "inout";
    };
  }

  private Object describeCircuit(Circuit circ, boolean withAttrs) {
    final var comps = new ArrayList<Component>(circ.getNonWires());
    comps.sort(Comparator.comparingInt((Component c) -> c.getLocation().getY())
        .thenComparingInt(c -> c.getLocation().getX()));
    final var compList = new ArrayList<Object>();
    for (final var c : comps) compList.add(describeComponent(circ, c, withAttrs));
    final var wires = new ArrayList<Object>();
    for (final var w : circ.getWires()) {
      wires.add(McpInspect.seg(w.getEnd0(), w.getEnd1()));
    }
    final var issues = new ArrayList<Object>();
    final var widthIssues = circ.getWidthIncompatibilityData();
    for (final var wi : widthIssues == null ? List.<WidthIncompatibilityData>of() : widthIssues) {
      final var pts = new ArrayList<Object>();
      for (var i = 0; i < wi.size(); i++) {
        pts.add(Json.obj("x", wi.getPoint(i).getX(), "y", wi.getPoint(i).getY(),
            "width", wi.getBitWidth(i).getWidth()));
      }
      issues.add(Json.obj("widthMismatch", pts));
    }
    final var out = Json.obj("circuit", circ.getName(), "components", compList, "wires", wires);
    if (!issues.isEmpty()) out.put("problems", issues);
    return out;
  }

  // =================================================================== diff

  private Object diffCircuit(Call c) throws Exception {
    final var proj = project(c);
    final var circ = circuit(proj, c.a);
    final var file = proj.getLogisimFile();
    final var buf = new ByteArrayOutputStream();
    file.write(buf, file.getLoader());
    final var empty = new McpInspect.XmlCircuit(List.of(), java.util.Set.of());
    final var now = McpInspect.parseCirc(buf.toByteArray()).getOrDefault(circ.getName(), empty);
    final var mainFile = file.getLoader() == null ? null : file.getLoader().getMainFile();
    var saved = empty;
    String baseline;
    String note = null;
    if (mainFile == null || !mainFile.isFile()) {
      baseline = null;
      note = "The project has never been saved; everything counts as added.";
    } else {
      baseline = mainFile.getAbsolutePath();
      final var all = McpInspect.parseCirc(Files.readAllBytes(mainFile.toPath()));
      final var s = all.get(circ.getName());
      if (s == null) {
        note = "Circuit '" + circ.getName() + "' does not exist in the saved file (new or "
            + "renamed since the last save).";
      } else {
        saved = s;
      }
    }
    final var out = McpInspect.diff(saved, now, xc -> {
      for (final var comp : circ.getNonWires()) {
        final var l = comp.getLocation();
        if (l.getX() == xc.x() && l.getY() == xc.y()
            && comp.getFactory().getName().equals(xc.type())) {
          return idOf(circ, comp);
        }
      }
      return null;
    });
    out.put("circuit", circ.getName());
    out.put("savedFile", baseline);
    out.put("projectDirty", proj.isFileDirty());
    if (note != null) out.put("note", note);
    return out;
  }

  // =================================================================== editing

  private static void commit(Project proj, CircuitMutation m, String what) {
    proj.doAction(m.toAction(StringUtil.constantGetter(what)));
  }

  private Object addComponent(Call c) throws Exception {
    final var a = c.a;
    final var proj = project(c);
    final var circ = circuit(proj, a);
    final var tool = findTool(proj, reqString(a, "type"), optString(a, "library"));
    final ComponentFactory factory = tool.getFactory();
    if (factory == circ.getSubcircuitFactory()) {
      throw new ToolException("A circuit cannot contain itself.");
    }
    final var attrs = factory.createAttributeSet();
    final var parsed = parseAttributes(attrs,
        a.get("attributes") instanceof Map<?, ?> m ? m : null);
    for (final var e : parsed.entrySet()) applyAttr(attrs, e.getKey(), e.getValue());
    final var loc = Location.create((int) reqLong(a, "x"), (int) reqLong(a, "y"), true);
    final var comp = factory.createComponent(loc, attrs);
    final var bds = comp.getBounds();
    if (bds.getX() < 0 || bds.getY() < 0) {
      throw new ToolException("Component would extend to negative coordinates " + bds
          + "; choose larger x/y.");
    }
    if (circ.hasConflict(comp)) {
      throw new ToolException("Location conflicts with an existing exclusive component.");
    }
    final var m = new CircuitMutation(circ);
    m.add(comp);
    commit(proj, m, "Add " + factory.getDisplayName());
    return describeComponent(circ, comp, true);
  }

  private static void addSegment(List<Wire> out, int x1, int y1, int x2, int y2, Integer viaX) {
    final var a = Location.create(x1, y1, true);
    final var b = Location.create(x2, y2, true);
    if (a.equals(b)) return;
    if (a.getX() == b.getX() || a.getY() == b.getY()) {
      out.add(Wire.create(a, b));
      return;
    }
    if (viaX == null) {
      final var m = Location.create(b.getX(), a.getY(), true);
      out.add(Wire.create(a, m));
      out.add(Wire.create(m, b));
    } else {
      final var vx = Location.create(viaX, 0, true).getX();
      final var m1 = Location.create(vx, a.getY(), true);
      final var m2 = Location.create(vx, b.getY(), true);
      if (!a.equals(m1)) out.add(Wire.create(a, m1));
      out.add(Wire.create(m1, m2));
      if (!m2.equals(b)) out.add(Wire.create(m2, b));
    }
  }

  private Object commitWires(Project proj, Circuit circ, List<Wire> wires, String what,
      java.util.Set<Location> intended) {
    if (wires.isEmpty()) return Json.obj("added", List.of());
    final var warnings = McpInspect.wireWarnings(circ, wires, intended, c -> idOf(circ, c));
    final var m = new CircuitMutation(circ);
    final var list = new ArrayList<Object>();
    for (final var w : wires) {
      m.add(w);
      list.add(McpInspect.seg(w.getEnd0(), w.getEnd1()));
    }
    commit(proj, m, what);
    final var out = Json.obj("added", list);
    if (!warnings.isEmpty()) out.put("warnings", warnings);
    return out;
  }

  private Object addWires(Call c) throws Exception {
    final var proj = project(c);
    final var circ = circuit(proj, c.a);
    if (!(c.a.get("wires") instanceof List<?> segs)) {
      throw new ToolException("'wires' is required");
    }
    final var wires = new ArrayList<Wire>();
    for (final var s : segs) {
      if (!(s instanceof Map<?, ?> seg)) throw new ToolException("Each wire must be an object");
      addSegment(wires, (int) reqLong(seg, "x1"), (int) reqLong(seg, "y1"),
          (int) reqLong(seg, "x2"), (int) reqLong(seg, "y2"), null);
    }
    return commitWires(proj, circ, wires, "Add wires", java.util.Set.of());
  }

  private EndData portOf(Circuit circ, Object spec) throws ToolException {
    if (!(spec instanceof Map<?, ?> p)) throw new ToolException("Port must be {component, port}");
    final var comp = findComponent(circ, reqString(p, "component"));
    final var idx = (int) reqLong(p, "port");
    final var ends = comp.getEnds();
    if (idx < 0 || idx >= ends.size()) {
      throw new ToolException("Component " + idOf(circ, comp) + " has ports 0.."
          + (ends.size() - 1));
    }
    return ends.get(idx);
  }

  private Object connect(Call c) throws Exception {
    final var proj = project(c);
    final var circ = circuit(proj, c.a);
    final var from = portOf(circ, c.a.get("from")).getLocation();
    final var to = portOf(circ, c.a.get("to")).getLocation();
    Integer via = c.a.get("via_x") instanceof Number n ? n.intValue() : null;
    if (via == null && from.getX() != to.getX() && from.getY() != to.getY()) {
      via = chooseJogX(circ, from, to);
    }
    final var wires = new ArrayList<Wire>();
    addSegment(wires, from.getX(), from.getY(), to.getX(), to.getY(), via);
    final var intended = new HashSet<Location>();
    intended.add(from);
    intended.add(to);
    return commitWires(proj, circ, wires, "Connect", intended);
  }

  /**
   * Picks the x of the vertical jog for an L/Z route so that none of the three new segments runs
   * along an existing wire or crosses a port/wire endpoint (which would short unrelated nets).
   */
  private static int chooseJogX(Circuit circ, Location from, Location to) {
    final var lo = Math.min(from.getX(), to.getX());
    final var hi = Math.max(from.getX(), to.getX());
    final var mid = Location.create((lo + hi) / 2, 0, true).getX();
    for (var d = 0; d <= 400; d += 10) {
      for (final var x : d == 0 ? new int[] {mid} : new int[] {mid - d, mid + d}) {
        if (x <= lo || x >= hi) continue;
        if (routeIsClear(circ, from, to, x)) return x;
      }
    }
    return mid;
  }

  private static boolean routeIsClear(Circuit circ, Location from, Location to, int x) {
    final var m1 = Location.create(x, from.getY(), false);
    final var m2 = Location.create(x, to.getY(), false);
    return segmentIsClear(circ, from, m1, from, to)
        && segmentIsClear(circ, m1, m2, from, to)
        && segmentIsClear(circ, m2, to, from, to);
  }

  /** True if segment a-b does not overlap existing wires or touch points other than its ends. */
  private static boolean segmentIsClear(Circuit circ, Location a, Location b,
      Location from, Location to) {
    if (a.equals(b)) return true;
    for (final var w : circ.getWires()) {
      if (McpInspect.overlap(a, b, w.getEnd0(), w.getEnd1())) return false;
    }
    for (final var p : circ.getAllLocations()) {
      if (p.equals(from) || p.equals(to)) continue;
      if (p.equals(a) || p.equals(b) || McpInspect.interior(a, b, p)) return false;
    }
    return true;
  }

  private Object setAttributes(Call c) throws Exception {
    final var proj = project(c);
    final var circ = circuit(proj, c.a);
    final var comp = findComponent(circ, reqString(c.a, "component"));
    if (!(c.a.get("attributes") instanceof Map<?, ?> given)) {
      throw new ToolException("'attributes' must be an object");
    }
    final var compAttrs = comp.getAttributeSet();
    final var parsed = parseAttributes(compAttrs, given);
    // Same path as the Properties panel (AttrTableComponentModel): a SetAttributeAction that
    // also snapshots attributes Logisim may change as a side effect, so undo restores them.
    final var act = new SetAttributeAction(circ, StringUtil.constantGetter("Set attributes"));
    final var changed = new ArrayList<String>();
    for (final var e : parsed.entrySet()) {
      final var attr = e.getKey();
      final var value = e.getValue();
      if (Objects.equals(compAttrs.getValue(attr), value)) continue;
      if (StdAttr.LABEL.equals(attr)) validateLabel(circ, comp, (String) value);
      @SuppressWarnings("unchecked")
      final var mayChange = compAttrs.attributesMayAlsoBeChanged((Attribute<Object>) attr, value);
      if (mayChange != null) {
        for (final var other : mayChange) act.set(comp, other, compAttrs.getValue(other));
      }
      act.set(comp, attr, value);
      changed.add(attr.getName());
    }
    if (!act.isEmpty()) proj.doAction(act);
    final var out = describeComponent(circ, comp, true);
    out.put("changed", changed);
    return out;
  }

  private static void validateLabel(Circuit circ, Component comp, String label)
      throws ToolException {
    if (label.isEmpty()) return;
    final var hdl = AppPreferences.HdlType.get();
    if (!SyntaxChecker.isVariableNameAcceptable(label, hdl, false)) {
      final var msg = SyntaxChecker.getErrorMessage(label, hdl);
      throw new ToolException("Invalid label '" + label + "'"
          + (msg == null ? "." : ": " + msg.replace('\n', ' ').trim()));
    }
    if (!Circuit.isCorrectLabelForCurrentHdl(circ.getName(), label, circ.getNonWires(),
        comp.getAttributeSet(), comp.getFactory(), false)) {
      throw new ToolException("Label '" + label + "' is already used in circuit '"
          + circ.getName() + "' (or clashes with the circuit name).");
    }
  }

  private Object delete(Call c) throws Exception {
    final var proj = project(c);
    final var circ = circuit(proj, c.a);
    final var m = new CircuitMutation(circ);
    final var removed = new ArrayList<Object>();
    if (c.a.get("components") instanceof List<?> ids) {
      for (final var id : ids) {
        final var comp = findComponent(circ, String.valueOf(id));
        m.remove(comp);
        removed.add(Json.obj("id", idOf(circ, comp), "alias", McpRegistry.locationAlias(comp)));
      }
    }
    if (c.a.get("wires") instanceof List<?> segs) {
      for (final var s : segs) {
        if (!(s instanceof Map<?, ?> seg)) continue;
        final var p1 = Location.create((int) reqLong(seg, "x1"), (int) reqLong(seg, "y1"), false);
        final var p2 = Location.create((int) reqLong(seg, "x2"), (int) reqLong(seg, "y2"), false);
        Wire hit = null;
        for (final var w : circ.getWires()) {
          if ((w.getEnd0().equals(p1) && w.getEnd1().equals(p2))
              || (w.getEnd0().equals(p2) && w.getEnd1().equals(p1))) {
            hit = w;
            break;
          }
        }
        if (hit == null) throw new ToolException("No wire from " + p1 + " to " + p2);
        m.remove(hit);
        removed.add(McpInspect.seg(p1, p2));
      }
    }
    if (removed.isEmpty()) throw new ToolException("Nothing to delete.");
    commit(proj, m, "Delete");
    return Json.obj("deleted", removed);
  }

  private Object move(Call c) throws Exception {
    final var proj = project(c);
    final var circ = circuit(proj, c.a);
    final var comp = findComponent(circ, reqString(c.a, "component"));
    final var loc = Location.create((int) reqLong(c.a, "x"), (int) reqLong(c.a, "y"), true);
    if (loc.equals(comp.getLocation())) return describeComponent(circ, comp, false);
    // Like a GUI drag (SelectionBase.translateHelper): share the attribute set so attribute
    // listeners (e.g. RAM state) stay attached; CircuitState moves the simulation data across.
    final var moved = comp.getFactory().createComponent(loc, comp.getAttributeSet());
    final var bds = moved.getBounds();
    if (bds.getX() < 0 || bds.getY() < 0) throw new ToolException("Negative coordinates.");
    final var m = new CircuitMutation(circ);
    m.replace(comp, moved);
    commit(proj, m, "Move");
    return describeComponent(circ, moved, false);
  }

  // =================================================================== simulation

  private static List<Component> pins(Circuit circ) {
    final var list = new ArrayList<Component>();
    for (final var c : circ.getNonWires()) {
      if (c.getFactory() instanceof Pin) list.add(c);
    }
    list.sort(Comparator.comparingInt((Component c) -> c.getLocation().getY())
        .thenComparingInt(c -> c.getLocation().getX()));
    return list;
  }

  private static boolean isInput(Component pin) {
    return Pin.FACTORY.isInputPin(Instance.getInstanceFor(pin));
  }

  private String pinName(Circuit circ, Component pin) {
    final var label = pin.getAttributeSet().getValue(StdAttr.LABEL);
    return label == null || label.isEmpty() ? idOf(circ, pin) : label;
  }

  private static BitWidth widthOf(Component pin) {
    return pin.getAttributeSet().getValue(StdAttr.WIDTH);
  }

  static Value parseValue(Object raw, BitWidth width) throws ToolException {
    if (raw instanceof Boolean b) return Value.createKnown(width, b ? 1 : 0);
    if (raw instanceof Number n) return Value.createKnown(width, n.longValue());
    var s = String.valueOf(raw).trim().toLowerCase(Locale.ROOT).replace("_", "");
    if (s.equals("x") || s.equals("u") || s.equals("unknown") || s.equals("z")) {
      return Value.createUnknown(width);
    }
    try {
      final long v;
      if (s.startsWith("0b")) {
        v = Long.parseUnsignedLong(s.substring(2), 2);
      } else if (s.startsWith("0x")) {
        v = Long.parseUnsignedLong(s.substring(2), 16);
      } else if (s.equals("true") || s.equals("high")) {
        v = 1;
      } else if (s.equals("false") || s.equals("low")) {
        v = 0;
      } else {
        v = Long.parseLong(s);
      }
      return Value.createKnown(width, v);
    } catch (NumberFormatException e) {
      throw new ToolException("Cannot parse value '" + raw + "' (use number, 0b.., 0x.. or x)");
    }
  }

  private static Object formatValue(Value v) {
    final var d = Json.obj("bits", v.toBinaryString());
    if (v.isFullyDefined()) {
      d.put("value", v.toLongValue());
      if (v.getWidth() > 4) d.put("hex", "0x" + v.toHexString());
    } else {
      d.put("value", null);
    }
    return d;
  }

  private Component resolvePin(Circuit circ, List<Component> pins, String key)
      throws ToolException {
    for (final var p : pins) if (pinName(circ, p).equals(key)) return p;
    for (final var p : pins) if (pinName(circ, p).equalsIgnoreCase(key)) return p;
    final var c = findComponent(circ, key);
    if (!(c.getFactory() instanceof Pin)) throw new ToolException(key + " is not a pin");
    return c;
  }

  private Map<String, Object> readPins(CircuitState state, Circuit circ) {
    final var inputs = new LinkedHashMap<String, Object>();
    final var outputs = new LinkedHashMap<String, Object>();
    for (final var p : pins(circ)) {
      final var v = Pin.FACTORY.getValue(state.getInstanceState(p));
      (isInput(p) ? inputs : outputs).put(pinName(circ, p), formatValue(v));
    }
    return Json.obj("inputs", inputs, "outputs", outputs);
  }

  private Object simulateFresh(Call c) throws Exception {
    final var proj = project(c);
    final var circ = circuit(proj, c.a);
    final var pins = pins(circ);
    final var state = CircuitState.createRootState(proj, circ, Thread.currentThread());
    for (final var p : pins) {
      if (isInput(p)) {
        Pin.FACTORY.driveInputPin(state.getInstanceState(p), Value.createKnown(widthOf(p), 0));
      }
    }
    if (c.a.get("inputs") instanceof Map<?, ?> given) {
      for (final var e : given.entrySet()) {
        final var pin = resolvePin(circ, pins, String.valueOf(e.getKey()));
        if (!isInput(pin)) throw new ToolException(pinName(circ, pin) + " is an output pin");
        Pin.FACTORY.driveInputPin(state.getInstanceState(pin),
            parseValue(e.getValue(), widthOf(pin)));
      }
    }
    final var prop = state.getPropagator();
    prop.propagate();
    final var out = readPins(state, circ);
    out.put("isolated", true);
    if (prop.isOscillating()) out.put("warning", "Circuit is oscillating; values are unreliable.");
    return out;
  }

  private Object truthTable(Call c) throws Exception {
    final var proj = project(c);
    final var circ = circuit(proj, c.a);
    final var pins = pins(circ);
    final var inputs = new ArrayList<Component>();
    final var outputs = new ArrayList<Component>();
    for (final var p : pins) (isInput(p) ? inputs : outputs).add(p);
    var totalBits = 0;
    for (final var p : inputs) totalBits += widthOf(p).getWidth();
    final var limit = Math.min(16, (int) optLong(c.a, "max_input_bits", 10));
    if (totalBits > limit) {
      throw new ToolException("Circuit has " + totalBits + " input bits; limit is " + limit
          + " (raise max_input_bits up to 16, or use simulate).");
    }
    final var header = new ArrayList<Object>();
    for (final var p : inputs) header.add(pinName(circ, p));
    for (final var p : outputs) header.add(pinName(circ, p));
    final var rows = new ArrayList<Object>();
    for (long row = 0; row < (1L << totalBits); row++) {
      final var state = CircuitState.createRootState(proj, circ, Thread.currentThread());
      final var cells = new ArrayList<Object>();
      var shift = totalBits;
      for (final var p : inputs) {
        final var w = widthOf(p).getWidth();
        shift -= w;
        final var v = (row >> shift) & ((1L << w) - 1);
        Pin.FACTORY.driveInputPin(state.getInstanceState(p), Value.createKnown(widthOf(p), v));
        cells.add(Value.createKnown(widthOf(p), v).toBinaryString());
      }
      final var prop = state.getPropagator();
      prop.propagate();
      for (final var p : outputs) {
        cells.add(prop.isOscillating() ? "E"
            : Pin.FACTORY.getValue(state.getInstanceState(p)).toBinaryString());
      }
      rows.add(cells);
    }
    return Json.obj("columns", header, "inputCount", inputs.size(), "rows", rows);
  }

  private static String showValue(Value v) {
    if (v == null) return null;
    final var bits = v.toBinaryString();
    return v.isFullyDefined() && v.getWidth() > 4 ? bits + " (0x" + v.toHexString() + ")" : bits;
  }

  private Object runTestVectors(Call c) throws Exception {
    final var proj = project(c);
    final var circ = circuit(proj, c.a);
    final var spec = reqString(c.a, "vectors");
    final var maxRows = Math.max(1, (int) optLong(c.a, "max_rows", 200));
    File file = null;
    var temp = false;
    if (!spec.contains("\n")) {
      final var f = new File(spec.trim());
      if (f.isFile()) file = f;
      else if (f.isAbsolute()) throw new ToolException("Test vector file not found: " + f);
    }
    if (file == null) {
      file = File.createTempFile("logisim-mcp-vectors", ".txt");
      Files.writeString(file.toPath(), spec, StandardCharsets.UTF_8);
      temp = true;
    }
    try {
      final TestVector vec;
      try {
        vec = new TestVector(file);
      } catch (IOException e) {
        throw new ToolException("Cannot parse test vector: " + e.getMessage());
      }
      final var state = CircuitState.createRootState(proj, circ, Thread.currentThread());
      final TestVectorEvaluator evaluator;
      try {
        evaluator = new TestVectorEvaluator(state, vec);
      } catch (TestException e) {
        throw new ToolException("Test vector does not match circuit '" + circ.getName() + "': "
            + e.getMessage());
      }
      final var pins = evaluator.getPins();
      final var failures = new ArrayList<Object>();
      final var passes = new ArrayList<Object>();
      final var result = evaluator.evaluate((row, report) -> {
        final var pass = report.isEmpty();
        if (pass && passes.size() + failures.size() >= maxRows) return;
        final var osc = state.getPropagator().isOscillating();
        final var inputs = new LinkedHashMap<String, Object>();
        final var checks = new ArrayList<Object>();
        final var data = vec.data.get(row);
        for (var i = 0; i < pins.length; i++) {
          final var isClock = pins[i].getFactory() instanceof Clock;
          final var isIn = pins[i].getFactory() instanceof Pin && Pin.FACTORY.isInputPin(pins[i]);
          final var ps = state.getInstanceState(pins[i].getComponent());
          if (isIn) {
            inputs.put(vec.columnName[i], showValue(data[i]));
            continue;
          }
          final var actual = isClock ? Clock.FACTORY.getValue(ps) : Pin.FACTORY.getValue(ps);
          final String expected;
          boolean ok;
          if (vec.isDontCare(row, i)) {
            expected = "<DC>";
            ok = true;
          } else if (vec.isFloating(row, i)) {
            expected = "<float>";
            ok = actual.isUnknown();
          } else {
            expected = showValue(data[i]);
            ok = data[i].compatible(actual);
          }
          if (osc) ok = false;
          checks.add(Json.obj("pin", vec.columnName[i], "expected", expected,
              "actual", osc ? "E (oscillating)" : showValue(actual), "ok", ok));
        }
        final var line = vec.lineNumbers != null && row < vec.lineNumbers.length
            ? vec.lineNumbers[row] : null;
        final var entry = Json.obj("row", row + 1, "line", line, "pass", pass,
            "inputs", inputs, "outputs", checks);
        (pass ? passes : failures).add(entry);
        if (!pass && passes.size() + failures.size() > maxRows && !passes.isEmpty()) {
          passes.remove(passes.size() - 1);
        }
      });
      final var rows = new ArrayList<Object>(failures);
      rows.addAll(passes);
      final var total = result[0] + result[1];
      final var out = Json.obj("circuit", circ.getName(), "isolated", true,
          "total", total, "passed", result[0], "failed", result[1], "allPassed", result[1] == 0,
          "rows", rows);
      if (rows.size() < total) {
        out.put("note", "Showing " + rows.size() + " of " + total + " rows (failures first).");
      }
      return out;
    } finally {
      if (temp) Files.deleteIfExists(file.toPath());
    }
  }

  /** Runs an action against the live simulator and waits (bounded) for it to settle. */
  private static void awaitPropagation(Simulator sim, Runnable action) throws Exception {
    final var latch = new CountDownLatch(1);
    final Simulator.Listener l = new Simulator.Listener() {
      @Override
      public void simulatorReset(Simulator.Event e) {
        latch.countDown();
      }

      @Override
      public void simulatorStateChanged(Simulator.Event e) {
        // not relevant
      }

      @Override
      public void propagationCompleted(Simulator.Event e) {
        latch.countDown();
      }
    };
    sim.addSimulatorListener(l);
    try {
      onEdt(() -> {
        action.run();
        return null;
      });
      latch.await(2, TimeUnit.SECONDS);
    } finally {
      sim.removeSimulatorListener(l);
    }
  }

  private Object pokeLive(Call c) throws Exception {
    final var proj = onEdt(() -> project(c));
    final var circ = onEdt(() -> circuit(proj, c.a));
    if (!(c.a.get("inputs") instanceof Map<?, ?> given)) {
      throw new ToolException("'inputs' needed");
    }
    awaitPropagation(proj.getSimulator(), () -> {
      try {
        final var state = proj.getCircuitState(circ);
        final var pins = pins(circ);
        for (final var e : given.entrySet()) {
          final var pin = resolvePin(circ, pins, String.valueOf(e.getKey()));
          if (!isInput(pin)) throw new ToolException(pinName(circ, pin) + " is an output pin");
          final var ps = state.getInstanceState(pin);
          Pin.FACTORY.driveInputPin(ps, parseValue(e.getValue(), widthOf(pin)));
          ps.fireInvalidated();
        }
      } catch (ToolException e) {
        throw new IllegalArgumentException(e.getMessage());
      }
    });
    return onEdt(() -> {
      final var out = readPins(proj.getCircuitState(circ), circ);
      if (!proj.getSimulator().isAutoPropagating()) {
        out.put("note", "Auto-propagate is off in Simulate menu; outputs may be stale.");
      }
      proj.repaintCanvas();
      return out;
    });
  }

  // =================================================================== memory

  private record MemTarget(Project proj, Circuit circ, Component comp,
      com.cburch.logisim.std.memory.MemContents contents) {}

  private MemTarget memTarget(Call c) throws Exception {
    final var proj = project(c);
    final var circ = circuit(proj, c.a);
    final var comp = findComponent(circ, reqString(c.a, "component"));
    McpMemory.memFactory(comp);
    return new MemTarget(proj, circ, comp, McpMemory.contents(proj, circ, comp));
  }

  private Map<String, Object> memHeader(MemTarget t) {
    return Json.obj("component", idOf(t.circ, t.comp), "type", t.comp.getFactory().getName(),
        "source", McpMemory.isRom(t.comp) ? "rom contents attribute"
            : "live simulation of circuit '" + t.circ.getName() + "'");
  }

  /** Lets the simulation and canvas see changed memory contents. */
  private static void memoryChanged(MemTarget t) {
    t.proj.getCircuitState(t.circ).getInstanceState(t.comp).fireInvalidated();
    t.proj.repaintCanvas();
  }

  private Object readMemory(Call c) throws Exception {
    final var t = memTarget(c);
    final var start = optLong(c.a, "start", 0);
    final var count = Math.min(4096, Math.max(0, optLong(c.a, "count", 64)));
    final var out = memHeader(t);
    @SuppressWarnings("unchecked")
    final var body = (Map<String, Object>) McpMemory.read(t.contents, start, count);
    out.putAll(body);
    return out;
  }

  private Object writeMemory(Call c) throws Exception {
    final var t = memTarget(c);
    final var address = reqLong(c.a, "address");
    if (!(c.a.get("values") instanceof List<?> raw) || raw.isEmpty()) {
      throw new ToolException("'values' must be a non-empty array");
    }
    final var words = McpMemory.parseWords(raw, t.contents.getValueWidth());
    McpMemory.write(t.proj, t.comp, t.contents, address, words);
    memoryChanged(t);
    final var out = memHeader(t);
    out.put("written", words.length);
    out.put("address", address);
    out.put("undoable", McpMemory.isRom(t.comp));
    @SuppressWarnings("unchecked")
    final var back = (Map<String, Object>) McpMemory.read(t.contents, address, words.length);
    out.put("words", back.get("words"));
    return out;
  }

  private Object exportMemory(Call c) throws Exception {
    final var t = memTarget(c);
    final var file = new File(reqString(c.a, "path"));
    if (!file.isAbsolute()) throw new ToolException("'path' must be absolute.");
    if (file.exists() && !optBool(c.a, "overwrite", false)) {
      throw new ToolException("File exists: " + file + " (pass overwrite=true to replace it).");
    }
    McpMemory.exportTo(t.contents, file);
    final var out = memHeader(t);
    out.put("exported", file.getAbsolutePath());
    out.put("format", McpMemory.HEX_FORMAT);
    return out;
  }

  private Object importMemory(Call c) throws Exception {
    final var t = memTarget(c);
    final var file = new File(reqString(c.a, "path"));
    if (!file.isFile()) throw new ToolException("File not found: " + file);
    McpMemory.importFrom(t.proj, t.comp, t.contents, file);
    memoryChanged(t);
    final var out = memHeader(t);
    out.put("imported", file.getAbsolutePath());
    out.put("undoable", McpMemory.isRom(t.comp));
    return out;
  }

  // =================================================================== rendering

  private Object render(Call c) throws Exception {
    final var proj = project(c);
    final var circ = circuit(proj, c.a);
    final var scale = Math.max(0.25, Math.min(4.0,
        c.a.get("scale") instanceof Number n ? n.doubleValue() : 1.5));
    final var probe = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
    final var probeG = probe.createGraphics();
    final var bds = circ.getBounds(probeG).expand(10);
    probeG.dispose();
    final var width = Math.max(1, (int) Math.round(bds.getWidth() * scale));
    final var height = Math.max(1, (int) Math.round(bds.getHeight() * scale));
    if ((long) width * height > 40_000_000L) {
      throw new ToolException("Image would be too large; use a smaller scale.");
    }
    final var img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
    final var base = img.createGraphics();
    base.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
    base.setColor(Color.WHITE);
    base.fillRect(0, 0, width, height);
    final var g = (Graphics2D) base.create();
    g.scale(scale, scale);
    g.translate(-bds.getX(), -bds.getY());
    g.setColor(Color.BLACK);
    final var frame = proj.getFrame();
    final java.awt.Component dest = frame != null ? frame.getCanvas() : null;
    final var ctx = new ComponentDrawContext(dest, circ, proj.getCircuitState(circ), base, g);
    circ.draw(ctx, null);
    g.dispose();
    base.dispose();
    final var bytes = new ByteArrayOutputStream();
    ImageIO.write(img, "PNG", bytes);
    return new ImageResult(Base64.getEncoder().encodeToString(bytes.toByteArray()),
        "Circuit '" + circ.getName() + "' — image origin is (" + bds.getX() + "," + bds.getY()
            + ") in circuit coordinates, scale " + scale + ".");
  }

  // =================================================================== argument helpers

  private static String optString(Map<?, ?> a, String key) {
    final var v = a.get(key);
    if (v == null) return null;
    final var s = v.toString();
    return s.isBlank() ? null : s;
  }

  private static String reqString(Map<?, ?> a, String key) throws ToolException {
    final var s = optString(a, key);
    if (s == null) throw new ToolException("'" + key + "' is required");
    return s;
  }

  private static long reqLong(Map<?, ?> a, String key) throws ToolException {
    final var v = a.get(key);
    if (v instanceof Number n) return n.longValue();
    if (v instanceof String s) {
      try {
        return Long.parseLong(s.trim());
      } catch (NumberFormatException ignored) {
        // reported below
      }
    }
    throw new ToolException("'" + key + "' must be an integer");
  }

  private static long optLong(Map<?, ?> a, String key, long dflt) throws ToolException {
    return a.get(key) == null ? dflt : reqLong(a, key);
  }

  private static boolean optBool(Map<?, ?> a, String key, boolean dflt) {
    final var v = a.get(key);
    if (v instanceof Boolean b) return b;
    if (v instanceof String s) return Boolean.parseBoolean(s);
    return dflt;
  }
}
