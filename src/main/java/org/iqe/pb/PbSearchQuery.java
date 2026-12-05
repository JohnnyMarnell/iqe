package org.iqe.pb;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Search query → predicate; a port of staff-infection's {@code src/emulator/js/search-query.js}.
 *
 * <p>A plain query is words separated by whitespace, every word a case-insensitive substring match,
 * all of them required. Operators only kick in when written in ALL CAPS:
 *
 * <pre>
 *   honey OR "rainbow melt"           either
 *   sound AND NOT spectro             both conditions
 *   (fire OR spark) 2d                parentheses group; adjacency is AND
 *   "rocket sparks"                   quotes keep whitespace inside one term
 * </pre>
 *
 * Precedence: NOT &gt; AND (explicit or implicit) &gt; OR. Malformed input is tolerated: a dangling
 * operator is dropped, an unclosed quote runs to the end, open parens close themselves, stray
 * closers are ignored.
 */
public final class PbSearchQuery {
  private PbSearchQuery() {}

  private static final class Tok {
    final String t;   // "(", ")", "AND", "OR", "NOT", "term"
    final String v;

    Tok(String t, String v) {
      this.t = t;
      this.v = v;
    }
  }

  /** AST node; exposed for tests via {@link #toString()}. */
  public static final class Node {
    final String op;   // term, not, and, or
    final String v;
    final List<Node> parts;

    Node(String op, String v, List<Node> parts) {
      this.op = op;
      this.v = v;
      this.parts = parts;
    }

    boolean eval(String needle) {
      switch (op) {
        case "term":
          return needle.contains(v);
        case "not":
          return !parts.get(0).eval(needle);
        case "and":
          for (Node p : parts) if (!p.eval(needle)) return false;
          return true;
        default:
          for (Node p : parts) if (p.eval(needle)) return true;
          return false;
      }
    }

    @Override
    public String toString() {
      if (op.equals("term")) return "\"" + v + "\"";
      StringBuilder sb = new StringBuilder("(").append(op);
      for (Node p : parts) sb.append(' ').append(p);
      return sb.append(')').toString();
    }
  }

  static List<Tok> tokenize(String q) {
    List<Tok> out = new ArrayList<>();
    String s = q == null ? "" : q;
    int i = 0;
    while (i < s.length()) {
      char c = s.charAt(i);
      if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
        i++;
        continue;
      }
      if (c == '(' || c == ')') {
        out.add(new Tok(String.valueOf(c), null));
        i++;
        continue;
      }
      if (c == '"') {
        int j = i + 1;
        while (j < s.length() && s.charAt(j) != '"') j++;
        String text = s.substring(i + 1, j);
        i = j < s.length() ? j + 1 : j;
        if (!text.isEmpty()) out.add(new Tok("term", text.toLowerCase()));
        continue;
      }
      int j = i;
      while (j < s.length() && !isBreak(s.charAt(j))) j++;
      String word = s.substring(i, j);
      i = j;
      if (word.equals("AND") || word.equals("OR") || word.equals("NOT")) out.add(new Tok(word, null));
      else out.add(new Tok("term", word.toLowerCase()));
    }
    return out;
  }

  /** JS {@code /[\s()"]/}. */
  private static boolean isBreak(char c) {
    return c == '(' || c == ')' || c == '"' || Character.isWhitespace(c) || c == ' ' || c == '﻿';
  }

  private static final class Parser {
    final List<Tok> tokens;
    int pos;

    Parser(List<Tok> tokens) {
      this.tokens = tokens;
    }

    Tok peek() {
      return pos < tokens.size() ? tokens.get(pos) : null;
    }

    Node parseOr() {
      List<Node> parts = new ArrayList<>();
      Node first = parseAnd();
      if (first != null) parts.add(first);
      while (peek() != null && peek().t.equals("OR")) {
        pos++;
        Node rhs = parseAnd();
        if (rhs != null) parts.add(rhs);
      }
      if (parts.isEmpty()) return null;
      return parts.size() == 1 ? parts.get(0) : new Node("or", null, parts);
    }

    Node parseAnd() {
      List<Node> parts = new ArrayList<>();
      for (;;) {
        Tok tok = peek();
        if (tok == null || tok.t.equals("OR") || tok.t.equals(")")) break;
        if (tok.t.equals("AND")) {
          pos++;
          continue;
        }
        Node n = parseNot();
        if (n != null) parts.add(n);
      }
      if (parts.isEmpty()) return null;
      return parts.size() == 1 ? parts.get(0) : new Node("and", null, parts);
    }

    Node parseNot() {
      Tok tok = peek();
      if (tok != null && tok.t.equals("NOT")) {
        pos++;
        Node inner = parseNot();
        return inner != null ? new Node("not", null, List.of(inner)) : null;
      }
      return parsePrimary();
    }

    Node parsePrimary() {
      Tok tok = peek();
      if (tok == null) return null;
      if (tok.t.equals("(")) {
        pos++;
        Node inner = parseOr();
        if (peek() != null && peek().t.equals(")")) pos++;   // else: unclosed, closes itself
        return inner;
      }
      if (tok.t.equals(")")) {   // stray closer
        pos++;
        return null;
      }
      if (tok.t.equals("term")) {
        pos++;
        return new Node("term", tok.v, null);
      }
      pos++;   // a dangling AND/OR/NOT with nothing usable after it
      return null;
    }
  }

  /** The parsed query, or null if there is nothing to filter on. */
  public static Node parse(String q) {
    List<Tok> tokens = tokenize(q);
    if (tokens.isEmpty()) return null;
    Parser p = new Parser(tokens);
    Node node = p.parseOr();
    // Anything left is a run of stray closers / operators; a second top-level group still counts.
    while (p.pos < tokens.size()) {
      Node more = p.parseOr();
      if (more != null) node = node != null ? new Node("and", null, List.of(node, more)) : more;
      else if (p.pos < tokens.size()) p.pos++;
    }
    return node;
  }

  /**
   * Compile a query. Returns null for an empty query (nothing to filter on), else a predicate over
   * the <em>lowercase</em> haystack.
   */
  public static Predicate<String> compile(String q) {
    Node ast = parse(q);
    if (ast == null) return null;
    return needle -> ast.eval(needle == null ? "" : needle);
  }
}
