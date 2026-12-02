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
import com.cburch.logisim.comp.Component;
import com.cburch.logisim.gui.hex.HexFile;
import com.cburch.logisim.instance.Instance;
import com.cburch.logisim.mcp.McpTools.ToolException;
import com.cburch.logisim.proj.Project;
import com.cburch.logisim.std.memory.Mem;
import com.cburch.logisim.std.memory.MemContents;
import com.cburch.logisim.std.memory.Rom;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Reading and writing RAM/ROM contents.
 *
 * <p>RAM contents live in the simulation state (the root simulation of the given circuit, the
 * same one the GUI shows when that circuit is opened as the top level); they are not saved with
 * the project and RAM writes are not undoable. ROM contents are the ROM's {@code contents}
 * attribute; ROM writes are recorded in the project's undo log and mark the project dirty.
 */
final class McpMemory {
  private McpMemory() {}

  static final String HEX_FORMAT = "v3.0 hex words addressed";

  static Mem memFactory(Component c) throws ToolException {
    if (c.getFactory() instanceof Mem mem) return mem;
    throw new ToolException(c.getFactory().getName() + " is not a memory (RAM/ROM) component.");
  }

  static boolean isRom(Component c) {
    return c.getFactory() instanceof Rom;
  }

  /** Returns the contents that the simulation actually uses for this component. */
  static MemContents contents(Project proj, Circuit circ, Component c) throws ToolException {
    final var mem = memFactory(c);
    if (isRom(c)) return Rom.getMemContents(Instance.getInstanceFor(c));
    final var state = proj.getCircuitState(circ);
    return mem.getContents(state.getInstanceState(c));
  }

  static String hexWord(long v, int width) {
    final var digits = Math.max(1, (width + 3) / 4);
    final var s = Long.toHexString(v);
    return s.length() >= digits ? s : "0".repeat(digits - s.length()) + s;
  }

  static long size(MemContents m) {
    return 1L << m.getLogLength();
  }

  static Object read(MemContents m, long start, long count) throws ToolException {
    final var size = size(m);
    if (start < 0 || start >= size) {
      throw new ToolException("start " + start + " is outside 0.." + (size - 1));
    }
    count = Math.max(0, Math.min(count, size - start));
    final var words = new ArrayList<Object>();
    for (var i = 0L; i < count; i++) words.add(hexWord(m.get(start + i), m.getValueWidth()));
    return Json.obj(
        "addrBits", m.getLogLength(),
        "dataBits", m.getValueWidth(),
        "size", size,
        "start", start,
        "count", count,
        "words", words);
  }

  static long[] parseWords(List<?> raw, int width) throws ToolException {
    final var mask = width >= 64 ? -1L : (1L << width) - 1;
    final var out = new long[raw.size()];
    for (var i = 0; i < out.length; i++) {
      final var v = raw.get(i);
      long val;
      if (v instanceof Number n) {
        val = n.longValue();
      } else {
        var s = String.valueOf(v).trim().toLowerCase(Locale.ROOT).replace("_", "");
        try {
          if (s.startsWith("0b")) {
            val = Long.parseUnsignedLong(s.substring(2), 2);
          } else if (s.startsWith("0x")) {
            val = Long.parseUnsignedLong(s.substring(2), 16);
          } else {
            // Bare strings are hex words, matching read_memory's output.
            val = Long.parseUnsignedLong(s, 16);
          }
        } catch (NumberFormatException e) {
          throw new ToolException("Cannot parse memory word '" + v + "' at index " + i
              + " (numbers are decimal; strings are hex, or use 0x../0b..)");
        }
      }
      if ((val & ~mask) != 0) {
        throw new ToolException("Word '" + v + "' at index " + i + " does not fit in "
            + width + " data bits");
      }
      out[i] = val;
    }
    return out;
  }

  /** Writes words; for ROMs this goes through the undo-tracked contents attribute. */
  static void write(Project proj, Component c, MemContents m, long address, long[] words)
      throws ToolException {
    final var size = size(m);
    if (address < 0 || address + words.length > size) {
      throw new ToolException("Write of " + words.length + " words at " + address
          + " exceeds memory size " + size);
    }
    if (isRom(c)) Rom.trackContentsChanges(m, proj);
    m.set(address, words);
  }

  static void exportTo(MemContents m, File file) throws IOException {
    HexFile.save(file, m, HEX_FORMAT);
  }

  /**
   * Parses a Logisim "v3.0 hex words" file (addressed or plain style, with optional {@code N*value}
   * run-lengths) into a new, sparse MemContents of the given shape. Implemented here rather than
   * via HexFile because HexFile's auto-detection may pop up modal dialogs, which would block the
   * GUI thread.
   */
  static MemContents parseHexWords(String text, int addrBits, int width) throws ToolException {
    final var lines = text.split("\\r?\\n", -1);
    var idx = 0;
    while (idx < lines.length && lines[idx].trim().isEmpty()) idx++;
    if (idx >= lines.length) throw new ToolException("File contains no data.");
    final var header = lines[idx].trim();
    if (!header.startsWith("v3.0 hex words")) {
      throw new ToolException("Expected a 'v3.0 hex words' header, found: " + header);
    }
    final var out = MemContents.create(addrBits, width, false);
    final var size = 1L << addrBits;
    final var mask = width >= 64 ? -1L : (1L << width) - 1;
    long addr = 0;
    for (var ln = idx + 1; ln < lines.length; ln++) {
      var line = lines[ln];
      final var hash = line.indexOf('#');
      if (hash >= 0) line = line.substring(0, hash);
      line = line.trim();
      if (line.isEmpty()) continue;
      final var colon = line.indexOf(':');
      if (colon >= 0) {
        try {
          var a = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
          if (a.startsWith("0x")) a = a.substring(2);
          addr = Long.parseLong(a, 16);
        } catch (NumberFormatException e) {
          throw new ToolException("Bad address on line " + (ln + 1) + ": " + lines[ln]);
        }
        line = line.substring(colon + 1).trim();
      }
      for (final var tok : line.split("\\s+")) {
        if (tok.isEmpty()) continue;
        long repeat = 1;
        var word = tok;
        final var star = tok.indexOf('*');
        if (star >= 0) {
          try {
            repeat = Long.parseLong(tok.substring(0, star));
          } catch (NumberFormatException e) {
            throw new ToolException("Bad run length on line " + (ln + 1) + ": " + tok);
          }
          word = tok.substring(star + 1);
        }
        final long val;
        try {
          val = Long.parseUnsignedLong(word, 16);
        } catch (NumberFormatException e) {
          throw new ToolException("Bad hex word on line " + (ln + 1) + ": " + tok);
        }
        if ((val & ~mask) != 0) {
          throw new ToolException("Word " + tok + " on line " + (ln + 1) + " exceeds "
              + width + " data bits");
        }
        if (repeat < 0 || addr + repeat > size) {
          throw new ToolException("Data on line " + (ln + 1) + " runs past the end of the "
              + size + "-word memory");
        }
        if (val != 0) out.fill(addr, repeat, val);
        addr += repeat;
      }
    }
    return out;
  }

  /**
   * Replaces the whole contents of {@code m} with the file's words. ROM imports are written in
   * chunks through {@link #write} so they are undoable.
   */
  static void importFrom(Project proj, Component c, MemContents m, File file)
      throws IOException, ToolException {
    final var text = Files.readString(file.toPath(), StandardCharsets.UTF_8);
    final var loaded = parseHexWords(text, m.getLogLength(), m.getValueWidth());
    final var size = size(m);
    if (!isRom(c)) {
      m.copyFrom(0, loaded, 0, (int) size);
      return;
    }
    final var chunk = 4096;
    for (long a = 0; a < size; a += chunk) {
      final var n = (int) Math.min(chunk, size - a);
      final var words = new long[n];
      for (var i = 0; i < n; i++) words[i] = loaded.get(a + i);
      write(proj, c, m, a, words);
    }
  }
}
