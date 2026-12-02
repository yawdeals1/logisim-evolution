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
import com.cburch.logisim.circuit.CircuitState;
import com.cburch.logisim.circuit.Wire;
import com.cburch.logisim.comp.Component;
import com.cburch.logisim.data.Location;
import com.cburch.logisim.instance.Instance;
import com.cburch.logisim.std.wiring.Pin;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;

/** Circuit diffing (against the saved file), validation, and wiring warnings. */
final class McpInspect {
  private McpInspect() {}

  static Map<String, Object> pt(Location l) {
    return Json.obj("x", l.getX(), "y", l.getY());
  }

  static Map<String, Object> seg(Location a, Location b) {
    return Json.obj("x1", a.getX(), "y1", a.getY(), "x2", b.getX(), "y2", b.getY());
  }

  // ====================================================================== diff

  /** One component as written in a .circ file. */
  record XmlComp(String type, int x, int y, Map<String, String> attrs) {
    String label() {
      return attrs.getOrDefault("label", "");
    }
  }

  /** A circuit as written in a .circ file. */
  record XmlCircuit(List<XmlComp> comps, Set<String> wires) {}

  /** Parses every circuit of a .circ document; returns circuit name -> contents. */
  static Map<String, XmlCircuit> parseCirc(byte[] xml) throws Exception {
    final var f = DocumentBuilderFactory.newInstance();
    f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    f.setExpandEntityReferences(false);
    final var doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
    final var out = new LinkedHashMap<String, XmlCircuit>();
    final var circs = doc.getDocumentElement().getElementsByTagName("circuit");
    for (var i = 0; i < circs.getLength(); i++) {
      final var ce = (Element) circs.item(i);
      final var comps = new ArrayList<XmlComp>();
      final var wires = new LinkedHashSet<String>();
      for (var n = ce.getFirstChild(); n != null; n = n.getNextSibling()) {
        if (!(n instanceof Element e)) continue;
        if (e.getTagName().equals("comp")) {
          final var loc = Location.parse(e.getAttribute("loc"));
          final var attrs = new LinkedHashMap<String, String>();
          for (var a = e.getFirstChild(); a != null; a = a.getNextSibling()) {
            if (a instanceof Element ae && ae.getTagName().equals("a")) {
              attrs.put(ae.getAttribute("name"),
                  ae.hasAttribute("val") ? ae.getAttribute("val") : ae.getTextContent());
            }
          }
          comps.add(new XmlComp(e.getAttribute("name"), loc.getX(), loc.getY(), attrs));
        } else if (e.getTagName().equals("wire")) {
          wires.add(wireKey(Location.parse(e.getAttribute("from")),
              Location.parse(e.getAttribute("to"))));
        }
      }
      out.put(ce.getAttribute("name"), new XmlCircuit(comps, wires));
    }
    return out;
  }

  static String wireKey(Location a, Location b) {
    final var lo = a.compareTo(b) <= 0 ? a : b;
    final var hi = lo == a ? b : a;
    return lo.getX() + "," + lo.getY() + "," + hi.getX() + "," + hi.getY();
  }

  private static Map<String, Object> wireObj(String key) {
    final var p = key.split(",");
    return Json.obj("x1", Integer.parseInt(p[0]), "y1", Integer.parseInt(p[1]),
        "x2", Integer.parseInt(p[2]), "y2", Integer.parseInt(p[3]));
  }

  private static String shorten(String v) {
    if (v == null) return null;
    final var oneLine = v.replace('\n', ' ');
    return oneLine.length() <= 80 ? oneLine : oneLine.substring(0, 77) + "... (" + v.length()
        + " chars)";
  }

  private static List<Object> attrChanges(XmlComp before, XmlComp after) {
    final var keys = new LinkedHashSet<String>(before.attrs.keySet());
    keys.addAll(after.attrs.keySet());
    final var out = new ArrayList<Object>();
    for (final var k : keys) {
      final var b = before.attrs.get(k);
      final var a = after.attrs.get(k);
      if (!Objects.equals(a, b)) {
        // An attribute missing on one side means "default value" in the .circ format.
        out.add(Json.obj("attribute", k, "before", b == null ? "(default)" : shorten(b),
            "after", a == null ? "(default)" : shorten(a)));
      }
    }
    return out;
  }

  /**
   * Compares a circuit's saved form with its current form. {@code idOf} maps a current (type,x,y)
   * to the MCP component id, or null.
   */
  static Map<String, Object> diff(XmlCircuit saved, XmlCircuit now,
      Function<XmlComp, String> idOf) {
    final var removed = new ArrayList<>(saved.comps);
    final var added = new ArrayList<XmlComp>();
    final var changed = new ArrayList<Object>();
    final var moved = new ArrayList<Object>();
    // 1. Same type at the same location: the same component (possibly with edited attributes).
    for (final var c : now.comps) {
      XmlComp match = null;
      for (final var s : removed) {
        if (s.type.equals(c.type) && s.x == c.x && s.y == c.y) {
          match = s;
          break;
        }
      }
      if (match == null) {
        added.add(c);
        continue;
      }
      removed.remove(match);
      final var ch = attrChanges(match, c);
      if (!ch.isEmpty()) {
        changed.add(Json.obj("id", idOf.apply(c), "type", c.type, "x", c.x, "y", c.y,
            "changes", ch));
      }
    }
    // 2. Pair the leftovers as moves: same type and same non-empty label, then identical attrs.
    for (final var pass : new int[] {0, 1}) {
      for (final Iterator<XmlComp> it = added.iterator(); it.hasNext(); ) {
        final var c = it.next();
        XmlComp match = null;
        for (final var s : removed) {
          if (!s.type.equals(c.type)) continue;
          final var ok = pass == 0
              ? !c.label().isEmpty() && c.label().equals(s.label())
              : s.attrs.equals(c.attrs);
          if (ok) {
            match = s;
            break;
          }
        }
        if (match == null) continue;
        removed.remove(match);
        it.remove();
        final var m = Json.obj("id", idOf.apply(c), "type", c.type,
            "from", Json.obj("x", match.x, "y", match.y), "to", Json.obj("x", c.x, "y", c.y));
        final var ch = attrChanges(match, c);
        if (!ch.isEmpty()) m.put("changes", ch);
        moved.add(m);
      }
    }
    final var addedOut = new ArrayList<Object>();
    for (final var c : added) {
      final var d = Json.obj("id", idOf.apply(c), "type", c.type, "x", c.x, "y", c.y);
      if (!c.label().isEmpty()) d.put("label", c.label());
      addedOut.add(d);
    }
    final var removedOut = new ArrayList<Object>();
    for (final var c : removed) {
      final var d = Json.obj("type", c.type, "x", c.x, "y", c.y);
      if (!c.label().isEmpty()) d.put("label", c.label());
      removedOut.add(d);
    }
    final var wiresAdded = new ArrayList<Object>();
    for (final var w : now.wires) if (!saved.wires.contains(w)) wiresAdded.add(wireObj(w));
    final var wiresRemoved = new ArrayList<Object>();
    for (final var w : saved.wires) if (!now.wires.contains(w)) wiresRemoved.add(wireObj(w));
    final var total = addedOut.size() + removedOut.size() + moved.size() + changed.size()
        + wiresAdded.size() + wiresRemoved.size();
    return Json.obj(
        "changed", total > 0,
        "componentsAdded", addedOut,
        "componentsRemoved", removedOut,
        "componentsMoved", moved,
        "attributesChanged", changed,
        "wiresAdded", wiresAdded,
        "wiresRemoved", wiresRemoved);
  }

  // ====================================================================== geometry helpers

  /** True if p lies on segment a-b strictly between its ends. */
  static boolean interior(Location a, Location b, Location p) {
    if (p.equals(a) || p.equals(b)) return false;
    if (a.getX() == b.getX()) {
      return p.getX() == a.getX() && p.getY() > Math.min(a.getY(), b.getY())
          && p.getY() < Math.max(a.getY(), b.getY());
    }
    if (a.getY() == b.getY()) {
      return p.getY() == a.getY() && p.getX() > Math.min(a.getX(), b.getX())
          && p.getX() < Math.max(a.getX(), b.getX());
    }
    return false;
  }

  /** Crossing point of a horizontal and a vertical segment interior to both, or null. */
  static Location crossing(Location a0, Location a1, Location b0, Location b1) {
    final var aVert = a0.getX() == a1.getX();
    final var bVert = b0.getX() == b1.getX();
    if (aVert == bVert) return null;
    final var h0 = aVert ? b0 : a0;
    final var h1 = aVert ? b1 : a1;
    final var v0 = aVert ? a0 : b0;
    final var v1 = aVert ? a1 : b1;
    final var p = Location.create(v0.getX(), h0.getY(), false);
    return interior(h0, h1, p) && interior(v0, v1, p) ? p : null;
  }

  /** True if collinear segments a and b share more than a single point. */
  static boolean overlap(Location a0, Location a1, Location b0, Location b1) {
    final var aVert = a0.getX() == a1.getX();
    final var bVert = b0.getX() == b1.getX();
    if (aVert != bVert) return false;
    if (aVert ? a0.getX() != b0.getX() : a0.getY() != b0.getY()) return false;
    final int s0;
    final int s1;
    final int t0;
    final int t1;
    if (aVert) {
      s0 = Math.min(a0.getY(), a1.getY());
      s1 = Math.max(a0.getY(), a1.getY());
      t0 = Math.min(b0.getY(), b1.getY());
      t1 = Math.max(b0.getY(), b1.getY());
    } else {
      s0 = Math.min(a0.getX(), a1.getX());
      s1 = Math.max(a0.getX(), a1.getX());
      t0 = Math.min(b0.getX(), b1.getX());
      t1 = Math.max(b0.getX(), b1.getX());
    }
    return s0 < t1 && t0 < s1;
  }

  /** Describes what sits at a point: the ports of non-wire components there. */
  private static List<Object> portsAt(Circuit circ, Location p, Function<Component, String> id) {
    final var out = new ArrayList<Object>();
    for (final var c : circ.getComponents(p)) {
      if (c instanceof Wire) continue;
      final var ends = c.getEnds();
      for (var i = 0; i < ends.size(); i++) {
        if (ends.get(i).getLocation().equals(p)) {
          out.add(Json.obj("component", id.apply(c), "port", i));
        }
      }
    }
    return out;
  }

  // ====================================================================== wiring warnings

  /**
   * Warnings for wires about to be added (computed against the circuit before the change).
   * {@code intended} are points the caller deliberately connects (e.g. the two ports of
   * 'connect'); endpoints on those are never reported.
   */
  static List<Object> wireWarnings(Circuit circ, List<Wire> newWires, Set<Location> intended,
      Function<Component, String> id) {
    final var out = new ArrayList<Object>();
    final var points = circ.getAllLocations();
    final var newEnds = new HashSet<Location>();
    for (final var w : newWires) {
      newEnds.add(w.getEnd0());
      newEnds.add(w.getEnd1());
    }
    for (final var w : newWires) {
      final var a = w.getEnd0();
      final var b = w.getEnd1();
      // Existing ports / wire ends lying inside the new segment: Logisim will split the new
      // wire there and connect to them.
      for (final var p : points) {
        if (!interior(a, b, p) || intended.contains(p)) continue;
        final var ports = portsAt(circ, p, id);
        out.add(Json.obj(
            "kind", ports.isEmpty() ? "passesThroughWireEnd" : "passesThroughPort",
            "wire", seg(a, b), "at", pt(p), "ports", ports,
            "message", "New wire passes over " + (ports.isEmpty() ? "a wire end" : "a port")
                + " at " + p + "; Logisim will CONNECT it there. Re-route if unintended."));
      }
      for (final var ex : circ.getWires()) {
        final var e0 = ex.getEnd0();
        final var e1 = ex.getEnd1();
        if (overlap(a, b, e0, e1)) {
          out.add(Json.obj("kind", "overlapsWire", "wire", seg(a, b), "existing", seg(e0, e1),
              "message", "New wire runs along an existing wire; the two nets will be merged."));
          continue;
        }
        for (final var end : new Location[] {a, b}) {
          if (interior(e0, e1, end) && !intended.contains(end)) {
            out.add(Json.obj("kind", "tJunction", "wire", seg(a, b), "at", pt(end),
                "existing", seg(e0, e1),
                "message", "New wire ends on the middle of an existing wire at " + end
                    + "; this creates a junction (the nets connect). Verify it is intended."));
          }
        }
        final var x = crossing(a, b, e0, e1);
        if (x != null) {
          out.add(Json.obj("kind", "crossesWire", "wire", seg(a, b), "at", pt(x),
              "existing", seg(e0, e1),
              "message", "New wire crosses an existing wire at " + x
                  + " WITHOUT connecting (no junction at crossings)."));
        }
      }
      for (final var end : new Location[] {a, b}) {
        var touches = points.contains(end) || intended.contains(end);
        if (!touches) {
          var n = 0;
          for (final var w2 : newWires) {
            if (w2.getEnd0().equals(end) || w2.getEnd1().equals(end) || w2.contains(end)) n++;
          }
          touches = n > 1;
        }
        if (!touches) {
          var onWire = false;
          for (final var ex : circ.getWires()) if (ex.contains(end)) onWire = true;
          touches = onWire;
        }
        if (!touches) {
          out.add(Json.obj("kind", "danglingEnd", "wire", seg(a, b), "at", pt(end),
              "message", "Wire end " + end + " does not touch any port or wire."));
        }
      }
    }
    return out;
  }

  // ====================================================================== check_circuit

  static Map<String, Object> check(Circuit circ, CircuitState live,
      Function<Component, String> id) {
    final var unconnected = new ArrayList<Object>();
    for (final var c : circ.getNonWires()) {
      final var ends = c.getEnds();
      for (var i = 0; i < ends.size(); i++) {
        final var loc = ends.get(i).getLocation();
        var others = 0;
        for (final var o : circ.getComponents(loc)) if (o != c) others++;
        if (others == 0) {
          unconnected.add(Json.obj("component", id.apply(c), "type", c.getFactory().getName(),
              "port", i, "x", loc.getX(), "y", loc.getY(),
              "direction", McpTools.direction(ends.get(i))));
        }
      }
    }

    final var dangling = new ArrayList<Object>();
    final var wires = new ArrayList<>(circ.getWires());
    for (final var w : wires) {
      for (final var end : new Location[] {w.getEnd0(), w.getEnd1()}) {
        final Collection<? extends Component> at = circ.getComponents(end);
        var others = 0;
        for (final var o : at) if (o != w) others++;
        if (others == 0) dangling.add(Json.obj("x", end.getX(), "y", end.getY(), "wire",
            seg(w.getEnd0(), w.getEnd1())));
      }
    }

    final var widths = new ArrayList<Object>();
    final var wi = circ.getWidthIncompatibilityData();
    if (wi != null) {
      for (final var d : wi) {
        final var pts = new ArrayList<Object>();
        for (var i = 0; i < d.size(); i++) {
          pts.add(Json.obj("x", d.getPoint(i).getX(), "y", d.getPoint(i).getY(),
              "width", d.getBitWidth(i).getWidth()));
        }
        widths.add(Json.obj("points", pts));
      }
    }

    final var crossings = new ArrayList<Object>();
    final var limit = 500;
    for (var i = 0; i < wires.size() && crossings.size() < limit; i++) {
      final var a = wires.get(i);
      for (var j = i + 1; j < wires.size() && crossings.size() < limit; j++) {
        final var b = wires.get(j);
        final var x = crossing(a.getEnd0(), a.getEnd1(), b.getEnd0(), b.getEnd1());
        if (x != null) {
          crossings.add(Json.obj("at", pt(x), "wires", List.of(seg(a.getEnd0(), a.getEnd1()),
              seg(b.getEnd0(), b.getEnd1()))));
        }
      }
    }
    final var through = new ArrayList<Object>();
    for (final var w : wires) {
      for (final var c : circ.getNonWires()) {
        final var ends = c.getEnds();
        for (var i = 0; i < ends.size(); i++) {
          if (interior(w.getEnd0(), w.getEnd1(), ends.get(i).getLocation())) {
            through.add(Json.obj("component", id.apply(c), "port", i,
                "wire", seg(w.getEnd0(), w.getEnd1())));
          }
        }
      }
    }

    final var overlapping = new ArrayList<Object>();
    final var comps = new ArrayList<>(circ.getNonWires());
    for (var i = 0; i < comps.size(); i++) {
      final var a = comps.get(i).getBounds();
      for (var j = i + 1; j < comps.size(); j++) {
        final var b = comps.get(j).getBounds();
        final var w = Math.min(a.getX() + a.getWidth(), b.getX() + b.getWidth())
            - Math.max(a.getX(), b.getX());
        final var h = Math.min(a.getY() + a.getHeight(), b.getY() + b.getHeight())
            - Math.max(a.getY(), b.getY());
        if (w > 0 && h > 0) {
          overlapping.add(Json.obj("components",
              List.of(id.apply(comps.get(i)), id.apply(comps.get(j))),
              "overlap", Json.obj("width", w, "height", h)));
        }
      }
    }

    final var badOutputs = new ArrayList<Object>();
    if (live != null) {
      for (final var c : circ.getNonWires()) {
        if (!(c.getFactory() instanceof Pin)) continue;
        if (Pin.FACTORY.isInputPin(Instance.getInstanceFor(c))) continue;
        final var v = Pin.FACTORY.getValue(live.getInstanceState(c));
        if (!v.isFullyDefined()) {
          badOutputs.add(Json.obj("component", id.apply(c), "label",
              c.getAttributeSet().getValue(com.cburch.logisim.instance.StdAttr.LABEL),
              "value", v.toBinaryString(),
              "problem", v.isErrorValue() ? "error" : "unknown/floating"));
        }
      }
    }

    final var errors = widths.size() + badOutputs.size();
    final var warnings = unconnected.size() + dangling.size() + through.size()
        + overlapping.size();
    final var out = Json.obj(
        "circuit", circ.getName(),
        "ok", errors == 0 && warnings == 0,
        "summary", Json.obj("errors", errors, "warnings", warnings,
            "info", crossings.size()),
        "widthMismatches", widths,
        "outputPinsErrorOrUnknown", badOutputs,
        "unconnectedPorts", unconnected,
        "danglingWireEnds", dangling,
        "portsOnWireInterior", through,
        "overlappingComponents", overlapping,
        "wireCrossingsWithoutJunction", crossings);
    if (crossings.size() >= limit) out.put("note", "Crossing list truncated at " + limit + ".");
    return out;
  }
}
