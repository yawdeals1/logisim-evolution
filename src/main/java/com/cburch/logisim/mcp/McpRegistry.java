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
import com.cburch.logisim.circuit.CircuitEvent;
import com.cburch.logisim.circuit.CircuitListener;
import com.cburch.logisim.comp.Component;
import com.cburch.logisim.proj.Project;
import com.cburch.logisim.proj.Projects;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Session-stable identifiers for open projects and for the components inside their circuits.
 *
 * <p>Project ids ({@code p1}, {@code p2}, ...) are assigned once per {@link Project} object and are
 * never reused, so closing a window never shifts the id of another one.
 *
 * <p>Component ids ({@code RAM#1}, {@code AND Gate#3}, ...) are assigned per circuit. Logisim
 * implements moves (both in the GUI and through the MCP) as a replacement of one component object
 * by another; we follow those replacements through the circuit's transaction events so an id
 * survives moves, attribute changes, and undo/redo.
 */
final class McpRegistry {

  // ------------------------------------------------------------------ projects

  private final Map<Project, String> projectIds = new WeakHashMap<>();
  private final Map<String, WeakReference<Project>> projectsById = new LinkedHashMap<>();
  /** Projects without a window (tests, headless use) that count as open until closed. */
  private final Map<Project, Boolean> headless = new WeakHashMap<>();
  private int nextProject = 1;

  synchronized String projectId(Project proj) {
    var id = projectIds.get(proj);
    if (id == null) {
      id = "p" + nextProject++;
      projectIds.put(proj, id);
      projectsById.put(id, new WeakReference<>(proj));
    }
    return id;
  }

  /** Registers a project that has no window; it is treated as open until {@link #forget}. */
  synchronized String registerHeadless(Project proj) {
    headless.put(proj, Boolean.TRUE);
    return projectId(proj);
  }

  synchronized void forget(Project proj) {
    headless.remove(proj);
  }

  static boolean hasLiveWindow(Project proj) {
    final var frame = proj.getFrame();
    return frame != null && frame.isDisplayable();
  }

  synchronized boolean isOpen(Project proj) {
    if (headless.containsKey(proj)) return true;
    // A freshly created window is only added to Projects' list once it has been shown, so
    // also accept projects whose frame is still alive.
    return Projects.getOpenProjects().contains(proj) || hasLiveWindow(proj);
  }

  synchronized Project projectById(String id) {
    final var ref = projectsById.get(id);
    final var proj = ref == null ? null : ref.get();
    return proj != null && isOpen(proj) ? proj : null;
  }

  /** All open projects, in id order (oldest first). */
  synchronized List<Project> openProjects() {
    for (final var p : Projects.getOpenProjects()) projectId(p);
    for (final var p : new ArrayList<>(headless.keySet())) projectId(p);
    final var out = new ArrayList<Project>();
    for (final var ref : projectsById.values()) {
      final var p = ref.get();
      if (p != null && isOpen(p)) out.add(p);
    }
    return out;
  }

  // ------------------------------------------------------------------ components

  /** Id bookkeeping for one circuit; follows component replacements via transaction events. */
  private static final class CircuitIds implements CircuitListener {
    final Map<Component, String> ids = new WeakHashMap<>();
    final Map<String, WeakReference<Component>> byId = new HashMap<>();
    final Map<String, Integer> counters = new HashMap<>();

    String assign(Component c) {
      var id = ids.get(c);
      if (id == null) {
        final var type = c.getFactory().getName();
        final var n = counters.merge(type, 1, Integer::sum);
        id = type + "#" + n;
        bind(c, id);
      }
      return id;
    }

    void bind(Component c, String id) {
      ids.put(c, id);
      byId.put(id, new WeakReference<>(c));
    }

    @Override
    public void circuitChanged(CircuitEvent event) {
      if (event.getAction() != CircuitEvent.TRANSACTION_DONE || event.getResult() == null) return;
      final var map = event.getResult().getReplacementMap(event.getCircuit());
      if (map == null) return;
      synchronized (this) {
        for (final var old : map.getRemovals()) {
          final var id = ids.get(old);
          if (id == null) continue;
          final var repls = map.getReplacementsFor(old);
          if (repls == null) continue;
          for (final var repl : repls) {
            // A move/attribute replacement keeps the factory; carry the id over.
            // (On undo the replacement is the original object, which already has this id.)
            final var existing = ids.get(repl);
            if (repl.getFactory() == old.getFactory() && (existing == null || existing.equals(id))) {
              bind(repl, id);
              break;
            }
          }
        }
      }
    }
  }

  private final Map<Circuit, CircuitIds> circuits = new WeakHashMap<>();

  private synchronized CircuitIds idsFor(Circuit circ) {
    var ci = circuits.get(circ);
    if (ci == null) {
      ci = new CircuitIds();
      circuits.put(circ, ci);
      circ.addCircuitListener(ci);
      // Assign in a deterministic (reading) order the first time we see the circuit.
      final var comps = new ArrayList<>(circ.getNonWires());
      comps.sort(Comparator.comparingInt((Component c) -> c.getLocation().getY())
          .thenComparingInt(c -> c.getLocation().getX()));
      for (final var c : comps) ci.assign(c);
    }
    return ci;
  }

  /** The stable id of a component of the given circuit, assigning one if needed. */
  String componentId(Circuit circ, Component c) {
    final var ci = idsFor(circ);
    synchronized (ci) {
      return ci.assign(c);
    }
  }

  /** The component currently holding the given stable id, or null. */
  Component componentById(Circuit circ, String id) {
    final var ci = idsFor(circ);
    synchronized (ci) {
      final var ref = ci.byId.get(id);
      final var c = ref == null ? null : ref.get();
      if (c != null && circ.contains(c) && id.equals(ci.ids.get(c))) return c;
      // The id may have moved on to a replacement we never saw (e.g. edited before listening).
      for (final var e : ci.ids.entrySet()) {
        if (e.getValue().equals(id) && circ.contains(e.getKey())) return e.getKey();
      }
      return null;
    }
  }

  /** Legacy, location-based alias: {@code Type@x,y}. Changes whenever the component moves. */
  static String locationAlias(Component c) {
    final var loc = c.getLocation();
    return c.getFactory().getName() + "@" + loc.getX() + "," + loc.getY();
  }
}
