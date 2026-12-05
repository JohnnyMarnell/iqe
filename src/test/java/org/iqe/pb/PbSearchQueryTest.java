package org.iqe.pb;

import static org.junit.jupiter.api.Assertions.*;

import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

class PbSearchQueryTest {
  private static boolean m(String q, String hay) {
    Predicate<String> p = PbSearchQuery.compile(q);
    assertNotNull(p, "query compiled to nothing: " + q);
    return p.test(hay.toLowerCase());
  }

  @Test
  void emptyQueriesFilterNothing() {
    assertNull(PbSearchQuery.compile(""));
    assertNull(PbSearchQuery.compile("   "));
    assertNull(PbSearchQuery.compile(null));
    assertNull(PbSearchQuery.compile("AND"));
    assertNull(PbSearchQuery.compile("()"));
    assertNull(PbSearchQuery.compile("\"\""));
  }

  @Test
  void plainWordsAreCaseInsensitiveSubstringsAllRequired() {
    assertTrue(m("FIRE spark", "Rocket Sparks on fire"));
    assertFalse(m("fire water", "Rocket Sparks on fire"));
    assertTrue(m("and or", "sand and ore"));        // lower-case and/or are ordinary words
  }

  @Test
  void operatorsOnlyInCaps() {
    assertTrue(m("honey OR \"rainbow melt\"", "rainbow melt 2d"));
    assertFalse(m("honey OR \"rainbow melt\"", "rainbow slow melt"));
    assertTrue(m("sound AND NOT spectro", "sound - blinkenlights"));
    assertFalse(m("sound AND NOT spectro", "sound - spectromatrix"));
    assertTrue(m("(fire OR spark) 2d", "sparkfire 2D"));
    assertFalse(m("(fire OR spark) 2d", "sparkfire 1D"));
    assertTrue(m("NOT NOT fire", "fire"));
  }

  @Test
  void precedenceIsNotThenAndThenOr() {
    assertEquals("(or \"a\" (and \"b\" \"c\"))", PbSearchQuery.parse("a OR b c").toString());
    assertEquals("(and (not \"a\") \"b\")", PbSearchQuery.parse("NOT a b").toString());
    assertEquals("(and (or \"a\" \"b\") \"c\")", PbSearchQuery.parse("(a OR b) AND c").toString());
  }

  @Test
  void malformedInputIsTolerated() {
    assertEquals("\"fire\"", PbSearchQuery.parse("fire OR").toString());          // dangling operator dropped
    assertEquals("\"fire\"", PbSearchQuery.parse("OR fire").toString());
    assertEquals("\"rocket sparks\"", PbSearchQuery.parse("\"rocket sparks").toString());   // unclosed quote
    assertEquals("(or \"a\" \"b\")", PbSearchQuery.parse("(a OR b").toString());  // unclosed paren
    assertEquals("(and \"a\" \"b\")", PbSearchQuery.parse("a ) b").toString());   // stray closer
    assertEquals("\"a\"", PbSearchQuery.parse("a NOT").toString());
  }
}
