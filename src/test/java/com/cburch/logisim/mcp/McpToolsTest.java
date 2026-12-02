/*
 * Logisim-evolution - digital logic design tool and simulator
 * Copyright by the Logisim-evolution developers
 *
 * https://github.com/logisim-evolution/
 *
 * This is free software released under GNU GPLv3 license
 */

package com.cburch.logisim.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cburch.logisim.file.LoadFailedException;
import com.cburch.logisim.file.Loader;
import com.cburch.logisim.proj.Project;
import com.cburch.logisim.proj.ProjectActions;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** End-to-end tests of the MCP tools against window-less projects. */
public class McpToolsTest {

  @TempDir File tempDir;

  private McpTools tools;
  private Project proj;
  private String pid;

  private static Project newProject(String name) {
    final var file = ProjectActions.createNewFile(null);
    if (name != null) file.setName(name);
    final var p = new Project(file);
    final var circ = file.getMainCircuit();
    circ.setProject(p);
    p.setCurrentCircuit(circ);
    return p;
  }

  @BeforeEach
  void setUp() {
    proj = newProject(null);
    tools = new McpTools();
    pid = tools.registerHeadlessProject(proj);
  }

  // ------------------------------------------------------------------ helpers

  private Map<?, ?> raw(String tool, Object... kv) {
    return (Map<?, ?>) tools.call(Json.obj("name", tool, "arguments", Json.obj(kv)));
  }

  private static String text(Map<?, ?> res) {
    return (String) ((Map<?, ?>) ((List<?>) res.get("content")).get(0)).get("text");
  }

  /** Calls a tool with the test project and asserts success. */
  private Map<?, ?> ok(String tool, Object... kv) {
    final var args = new ArrayList<>(List.of(kv));
    args.add(0, "project");
    args.add(1, pid);
    final var res = raw(tool, args.toArray());
    assertFalse(Boolean.TRUE.equals(res.get("isError")), tool + " failed: " + text(res));
    return (Map<?, ?>) res.get("structuredContent");
  }

  /** Calls a tool with the test project and asserts failure; returns the message. */
  private String err(String tool, Object... kv) {
    final var args = new ArrayList<>(List.of(kv));
    args.add(0, "project");
    args.add(1, pid);
    final var res = raw(tool, args.toArray());
    assertEquals(Boolean.TRUE, res.get("isError"), tool + " unexpectedly succeeded: " + text(res));
    return text(res);
  }

  private static List<?> words(Map<?, ?> res) {
    return (List<?>) res.get("words");
  }

  private Map<?, ?> component(String id) {
    for (final var c : (List<?>) ok("get_circuit").get("components")) {
      final var m = (Map<?, ?>) c;
      if (id.equals(m.get("id"))) return m;
    }
    return null;
  }

  // ------------------------------------------------------------------ acceptance: RAM/ROM ids

  @Test
  public void memoryComponentsResolveByIdThroughEditsAndMoves() {
    final var ram = ok("add_component", "type", "RAM", "x", 450, "y", 190);
    final var ramId = (String) ram.get("id");
    assertEquals("RAM#1", ramId);
    assertEquals("RAM@450,190", ram.get("alias"));
    final var rom = ok("add_component", "type", "ROM", "x", 450, "y", 500);
    final var romId = (String) rom.get("id");

    // The original bug: the location form returned by add_component could not be resolved.
    ok("set_attributes", "component", "RAM@450,190",
        "attributes", Json.obj("addrWidth", 4, "dataWidth", 8));
    ok("set_attributes", "component", "ROM@450,500",
        "attributes", Json.obj("addrWidth", 4, "dataWidth", 8));

    // Live RAM contents survive attribute changes made through the Properties-panel path.
    ok("write_memory", "component", ramId, "address", 2, "values", List.of("ab", 16, "0x7f"));
    ok("set_attributes", "component", ramId, "attributes", Json.obj("enables", "line"));
    ok("set_attributes", "component", ramId, "attributes", Json.obj("type", "nonvolatile"));
    assertEquals(List.of("ab", "10", "7f"),
        words(ok("read_memory", "component", ramId, "start", 2, "count", 3)));

    // connect to a RAM port.
    final var ramPorts = (List<?>) ram.get("ports");
    final var addrPort = (Map<?, ?>) ramPorts.get(0);
    final var pin = ok("add_component", "type", "Pin", "x", 300,
        "y", ((Number) addrPort.get("y")).intValue(),
        "attributes", Json.obj("width", 4, "label", "addr"));
    ok("connect", "from", Json.obj("component", pin.get("id"), "port", 0),
        "to", Json.obj("component", ramId, "port", 0));

    // Move, then keep using the same id; contents and id survive.
    ok("move_component", "component", ramId, "x", 600, "y", 300);
    final var moved = component(ramId);
    assertNotNull(moved, "RAM id must survive a move");
    assertEquals(600L, ((Number) moved.get("x")).longValue());
    ok("set_attributes", "component", ramId, "attributes", Json.obj("label", "mem"));
    assertEquals(List.of("ab", "10", "7f"),
        words(ok("read_memory", "component", ramId, "start", 2, "count", 3)));
    // The old location alias no longer matches, and the error lists what exists.
    final var stale = err("set_attributes", "component", "RAM@450,190",
        "attributes", Json.obj("label", "x"));
    assertTrue(stale.contains(ramId) && stale.contains("RAM@600,300"), stale);

    // Undo the move: the id follows the component back.
    ok("undo");
    ok("undo");
    assertEquals(450L, ((Number) component(ramId).get("x")).longValue());
    ok("redo");

    // ROM writes go through the contents attribute and are undoable.
    final var w = ok("write_memory", "component", romId, "address", 0, "values", List.of(1, 2, 3));
    assertEquals(Boolean.TRUE, w.get("undoable"));
    assertEquals(List.of("01", "02", "03"),
        words(ok("read_memory", "component", romId, "count", 3)));
    assertTrue(proj.isFileDirty());
    ok("undo");
    assertEquals(List.of("00", "00", "00"),
        words(ok("read_memory", "component", romId, "count", 3)));

    // Values that do not fit are rejected.
    assertTrue(err("write_memory", "component", romId, "address", 0, "values", List.of(256))
        .contains("does not fit"));
    assertTrue(err("write_memory", "component", romId, "address", 15, "values", List.of(1, 2))
        .contains("exceeds"));

    ok("delete", "components", List.of(ramId, romId));
    final var left = (List<?>) ok("get_circuit").get("components");
    for (final var c : left) {
      final var type = ((Map<?, ?>) c).get("type");
      assertTrue(!"RAM".equals(type) && !"ROM".equals(type), "memory not deleted");
    }
  }

  @Test
  public void lookupFailureListsExistingIds() {
    ok("add_component", "type", "Pin", "x", 100, "y", 100, "attributes", Json.obj("label", "A"));
    final var msg = err("move_component", "component", "Nope#7", "x", 10, "y", 10);
    assertTrue(msg.contains("Pin#1") && msg.contains("Pin@100,100") && msg.contains("'A'"), msg);
    // Labels work as references too.
    ok("move_component", "component", "A", "x", 200, "y", 100);
  }

  @Test
  public void memoryHexRoundTrip() throws Exception {
    final var ramId = (String) ok("add_component", "type", "RAM", "x", 300, "y", 300,
        "attributes", Json.obj("addrWidth", 4, "dataWidth", 8)).get("id");
    ok("write_memory", "component", ramId, "address", 0, "values", List.of("de", "ad", "be", "ef"));
    final var f = new File(tempDir, "ram.hex");
    ok("export_memory", "component", ramId, "path", f.getAbsolutePath());
    assertTrue(Files.readString(f.toPath()).startsWith("v3.0 hex words"));
    assertTrue(err("export_memory", "component", ramId, "path", f.getAbsolutePath())
        .contains("overwrite"));
    ok("write_memory", "component", ramId, "address", 0, "values", List.of(0, 0, 0, 0));
    ok("import_memory", "component", ramId, "path", f.getAbsolutePath());
    assertEquals(List.of("de", "ad", "be", "ef"),
        words(ok("read_memory", "component", ramId, "count", 4)));
  }

  @Test
  public void hexWordsParser() throws Exception {
    final var plain = McpMemory.parseHexWords("v3.0 hex words plain\n1 2 3*ff # c\n4\n", 4, 8);
    assertEquals(0xffL, plain.get(4));
    assertEquals(4L, plain.get(5));
    final var addr = McpMemory.parseHexWords("v3.0 hex words addressed\n0a: 11 22\n", 4, 8);
    assertEquals(0x22L, addr.get(11));
    assertEquals(0L, addr.get(0));
  }

  // ------------------------------------------------------------------ acceptance: targeting

  @Test
  public void mutatingCallWithoutProjectIsRejected() {
    final var res = raw("add_component", "type", "Pin", "x", 100, "y", 100);
    assertEquals(Boolean.TRUE, res.get("isError"));
    assertTrue(text(res).contains("'project' is required"), text(res));
    assertTrue(text(res).contains(pid), "error should list open projects: " + text(res));
    assertTrue(raw("save_project").get("isError") != null);
    assertTrue(raw("create_circuit", "name", "x").get("isError") != null);
    // Indices are refused outright.
    assertTrue(text(raw("add_component", "project", 0, "type", "Pin", "x", 1, "y", 1))
        .contains("indices"));
    // Nothing was added.
    assertTrue(((List<?>) ok("get_circuit").get("components")).isEmpty());

    // Read-only tools may default, but report which project they used.
    final var ro = raw("get_circuit");
    final var sc = (Map<?, ?>) ro.get("structuredContent");
    final var used = (Map<?, ?>) sc.get("project");
    assertEquals(pid, used.get("id"));
    assertNotNull(used.get("defaulted"));
  }

  @Test
  public void ambiguousProjectNamesAreRejected() {
    final var a = newProject("Lab");
    final var b = newProject("Lab");
    final var ida = tools.registerHeadlessProject(a);
    final var idb = tools.registerHeadlessProject(b);
    assertNotEquals(ida, idb);
    final var res = raw("add_component", "project", "Lab", "type", "Pin", "x", 1, "y", 1);
    assertTrue(text(res).contains("ambiguous") && text(res).contains(ida)
        && text(res).contains(idb), text(res));
    final var good = raw("add_component", "project", idb, "type", "Pin", "x", 100, "y", 100);
    assertFalse(Boolean.TRUE.equals(good.get("isError")), text(good));
    assertEquals(1, b.getLogisimFile().getMainCircuit().getNonWires().size());
    assertEquals(0, a.getLogisimFile().getMainCircuit().getNonWires().size());
    // Ids are stable: listing shows both, flagged as ambiguous by name.
    final var list = (List<?>) ((Map<?, ?>) raw("list_projects").get("structuredContent"))
        .get("projects");
    var flagged = 0;
    for (final var p : list) {
      if (Boolean.TRUE.equals(((Map<?, ?>) p).get("nameIsAmbiguous"))) flagged++;
    }
    assertEquals(2, flagged);
  }

  // ------------------------------------------------------------------ acceptance: close/reload

  @Test
  public void closeAndReloadRefuseDirtyProject() {
    ok("add_component", "type", "Pin", "x", 100, "y", 100);
    assertTrue(proj.isFileDirty());
    assertTrue(err("close_project").contains("unsaved changes"));
    assertTrue(err("reload_project").contains("unsaved changes"));
    assertTrue(err("close_project", "discard_changes", false).contains("unsaved changes"));
    // Still open and usable.
    ok("get_circuit");
    final var closed = ok("close_project", "discard_changes", true);
    assertEquals(Boolean.TRUE, closed.get("discardedChanges"));
    assertTrue(text(raw("get_circuit", "project", pid)).contains("No project is open")
        || text(raw("get_circuit", "project", pid)).contains("No open project"));
  }

  // ------------------------------------------------------------------ circuits

  @Test
  public void circuitManagement() {
    ok("create_circuit", "name", "half_adder");
    assertTrue(err("create_circuit", "name", "HALF_ADDER").contains("already exists"));
    ok("add_component", "circuit", "main", "type", "half_adder", "x", 300, "y", 300);
    assertTrue(err("delete_circuit", "circuit", "half_adder").contains("used as a subcircuit"));
    ok("rename_circuit", "circuit", "half_adder", "new_name", "ha");
    assertNotNull(proj.getLogisimFile().getCircuit("ha"));
    final var sub = (Map<?, ?>) ((List<?>) ok("get_circuit", "circuit", "main")
        .get("components")).get(0);
    ok("delete", "circuit", "main", "components", List.of(sub.get("id")));
    ok("delete_circuit", "circuit", "ha");
    assertTrue(err("delete_circuit", "circuit", "main").contains("only circuit"));
  }

  // ------------------------------------------------------------------ diff / check / warnings

  @Test
  public void diffReportsChangesSinceSnapshot() throws Exception {
    final var circ = proj.getLogisimFile().getMainCircuit();
    final var pin = (String) ok("add_component", "type", "Pin", "x", 100, "y", 100,
        "attributes", Json.obj("label", "A")).get("id");
    final var gate = (String) ok("add_component", "type", "NOT Gate", "x", 300, "y", 200).get("id");
    final var before = McpInspect.parseCirc(xml()).get(circ.getName());

    ok("move_component", "component", pin, "x", 100, "y", 150);
    ok("set_attributes", "component", gate, "attributes", Json.obj("facing", "south"));
    ok("add_component", "type", "Pin", "x", 500, "y", 500);
    ok("add_wires", "wires", List.of(Json.obj("x1", 100, "y1", 150, "x2", 200, "y2", 150)));
    final var after = McpInspect.parseCirc(xml()).get(circ.getName());

    final var d = McpInspect.diff(before, after, xc -> xc.type() + "@" + xc.x());
    assertEquals(Boolean.TRUE, d.get("changed"));
    assertEquals(1, ((List<?>) d.get("componentsMoved")).size());
    assertEquals(1, ((List<?>) d.get("attributesChanged")).size());
    assertEquals(1, ((List<?>) d.get("componentsAdded")).size());
    assertEquals(0, ((List<?>) d.get("componentsRemoved")).size());
    assertEquals(1, ((List<?>) d.get("wiresAdded")).size());

    // The tool itself: a never-saved project reports everything as added.
    final var t = ok("diff_circuit");
    assertNotNull(t.get("note"));
    assertEquals(3, ((List<?>) t.get("componentsAdded")).size());
  }

  private byte[] xml() {
    final var out = new ByteArrayOutputStream();
    proj.getLogisimFile().write(out, proj.getLogisimFile().getLoader());
    return out.toByteArray();
  }

  @Test
  public void checkCircuitFindsProblems() {
    ok("add_component", "type", "Pin", "x", 100, "y", 100);
    ok("add_component", "type", "AND Gate", "x", 400, "y", 300);
    ok("add_component", "type", "OR Gate", "x", 410, "y", 300);
    ok("add_wires", "wires", List.of(
        Json.obj("x1", 600, "y1", 500, "x2", 700, "y2", 500),
        Json.obj("x1", 650, "y1", 450, "x2", 650, "y2", 550)));
    final var r = ok("check_circuit");
    assertEquals(Boolean.FALSE, r.get("ok"));
    assertFalse(((List<?>) r.get("unconnectedPorts")).isEmpty());
    assertEquals(1, ((List<?>) r.get("overlappingComponents")).size());
    assertEquals(4, ((List<?>) r.get("danglingWireEnds")).size());
    assertEquals(1, ((List<?>) r.get("wireCrossingsWithoutJunction")).size());
  }

  @Test
  public void addWiresWarnsAboutUnintendedJunctions() {
    ok("add_component", "type", "Pin", "x", 200, "y", 100);
    ok("add_wires", "wires", List.of(Json.obj("x1", 300, "y1", 50, "x2", 300, "y2", 150)));
    // Passes over the pin's port, crosses the vertical wire, and dangles at the far end.
    final var r = ok("add_wires", "wires",
        List.of(Json.obj("x1", 150, "y1", 100, "x2", 350, "y2", 100)));
    final var kinds = new HashMap<String, Integer>();
    for (final var w : (List<?>) r.get("warnings")) {
      kinds.merge((String) ((Map<?, ?>) w).get("kind"), 1, Integer::sum);
    }
    assertTrue(kinds.containsKey("passesThroughPort"), kinds.toString());
    assertTrue(kinds.containsKey("crossesWire"), kinds.toString());
    assertTrue(kinds.containsKey("danglingEnd"), kinds.toString());
    // A T-junction onto the middle of a wire.
    final var t = ok("add_wires", "wires",
        List.of(Json.obj("x1", 400, "y1", 50, "x2", 300, "y2", 50),
            Json.obj("x1", 500, "y1", 120, "x2", 300, "y2", 120)));
    var tj = false;
    for (final var w : (List<?>) t.get("warnings")) {
      if ("tJunction".equals(((Map<?, ?>) w).get("kind"))) tj = true;
    }
    assertTrue(tj, String.valueOf(t.get("warnings")));
  }

  // ------------------------------------------------------------------ test vectors

  @Test
  public void runTestVectorsReportsPerRow() {
    ok("add_component", "type", "Pin", "x", 100, "y", 100, "attributes", Json.obj("label", "A"));
    ok("add_component", "type", "Pin", "x", 200, "y", 100,
        "attributes", Json.obj("label", "Y", "type", "output"));
    ok("add_wires", "wires", List.of(Json.obj("x1", 100, "y1", 100, "x2", 200, "y2", 100)));
    final var r = ok("run_test_vectors", "vectors", "A Y\n0 0\n1 1\n1 0\n");
    assertEquals(3L, ((Number) r.get("total")).longValue());
    assertEquals(2L, ((Number) r.get("passed")).longValue());
    assertEquals(1L, ((Number) r.get("failed")).longValue());
    final var first = (Map<?, ?>) ((List<?>) r.get("rows")).get(0);
    assertEquals(Boolean.FALSE, first.get("pass"));
    final var out = (Map<?, ?>) ((List<?>) first.get("outputs")).get(0);
    assertEquals("0", out.get("expected"));
    assertEquals("1", out.get("actual"));
    assertTrue(err("run_test_vectors", "vectors", "B Y\n0 0\n").contains("does not match"));
  }

  // ------------------------------------------------------------------ dialog-free opening

  @Test
  @Timeout(60) // a modal dialog would hang here instead of returning an error
  public void openProjectReportsBrokenFileInsteadOfShowingDialog() throws Exception {
    final var broken = new File(tempDir, "broken.circ");
    Files.writeString(broken.toPath(), "<?xml version=\"1.0\"?><project><circuit name=");
    final var res = raw("open_project", "path", broken.getAbsolutePath());
    assertEquals(Boolean.TRUE, res.get("isError"));
    assertTrue(text(res).contains("Could not open"), text(res));
  }

  @Test
  @Timeout(60)
  public void openProjectRefusesUndecidedAutosave() throws Exception {
    final var circ = new File(tempDir, "lab.circ");
    Files.writeString(circ.toPath(), "<project/>");
    Files.writeString(new File(tempDir, ".lab.circ.autosave").toPath(), "<project/>");
    final var res = raw("open_project", "path", circ.getAbsolutePath());
    assertEquals(Boolean.TRUE, res.get("isError"));
    assertTrue(text(res).contains("autosave=\"load\"") && text(res).contains("ignore"),
        text(res));
    assertTrue(new File(tempDir, ".lab.circ.autosave").exists(), "autosave must be kept");
    assertTrue(text(raw("open_project", "path", circ.getAbsolutePath(), "autosave", "maybe"))
        .contains("must be"));
  }

  @Test
  @Timeout(60)
  public void loaderNonInteractiveModeCollectsInsteadOfPrompting() throws Exception {
    // References a library file that does not exist: interactively Logisim would show a
    // message and a file chooser asking where it is.
    final var f = new File(tempDir, "needs_lib.circ");
    Files.writeString(f.toPath(), """
        <?xml version="1.0" encoding="UTF-8" standalone="no"?>
        <project source="3.9.0" version="1.0">
          <lib desc="file#does_not_exist.circ" name="0"/>
          <main name="main"/>
          <circuit name="main"/>
        </project>
        """);
    final var loader = new Loader(null);
    loader.beginNonInteractive(1);
    var failed = false;
    try {
      loader.openLogisimFile(f);
    } catch (LoadFailedException | RuntimeException e) {
      failed = true;
    }
    final var collected = loader.endNonInteractive();
    assertTrue(failed || !collected.get(0).isEmpty(), "missing library must be reported");
    // Leaving the mode clears it.
    assertTrue(loader.endNonInteractive().get(0).isEmpty());
  }

  // ------------------------------------------------------------------ annotations

  @Test
  public void annotationsAndRequiredProject() {
    final var readOnly = Set.of("list_projects", "get_circuit", "get_project_xml",
        "list_libraries", "describe_component", "render_circuit", "truth_table",
        "read_live_values", "simulate", "read_memory", "diff_circuit", "check_circuit",
        "run_test_vectors");
    final var destructive = Set.of("delete", "close_project", "reload_project",
        "delete_circuit");
    final var seen = new HashMap<String, Map<?, ?>>();
    for (final var def : tools.definitions()) {
      final var m = (Map<?, ?>) def;
      seen.put((String) m.get("name"), m);
    }
    for (final var e : seen.entrySet()) {
      final var ann = (Map<?, ?>) e.getValue().get("annotations");
      final var name = e.getKey();
      assertEquals(readOnly.contains(name), ann.get("readOnlyHint"), name);
      if (!readOnly.contains(name)) {
        assertEquals(destructive.contains(name), ann.get("destructiveHint"), name);
        final var schema = (Map<?, ?>) e.getValue().get("inputSchema");
        final var props = (Map<?, ?>) schema.get("properties");
        if (props.containsKey("project")) {
          assertTrue(((List<?>) schema.get("required")).contains("project"), name);
        }
      }
    }
    for (final var n : readOnly) assertTrue(seen.containsKey(n), n);
    for (final var n : destructive) assertTrue(seen.containsKey(n), n);
    assertTrue(((String) seen.get("simulate").get("description")).contains("ISOLATED"));
    for (final var n : List.of("write_memory", "close_project", "reload_project",
        "rename_circuit", "import_memory", "export_memory")) {
      assertTrue(seen.containsKey(n), n);
    }
    // Definitions must survive serialisation.
    Json.parse(Json.write(tools.definitions()));
  }
}
