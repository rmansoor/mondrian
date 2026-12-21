/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2026 by Pentaho Canada Inc. : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2030-06-15
 ******************************************************************************/


package mondrian.rolap;

import com.google.common.collect.Interner;
import com.google.common.collect.Interners;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The cache key of a {@link SqlContextConstraint}. For a role that sees a hierarchy in part, the key holds every member
 * the role may see, which can be tens of thousands. The member caches look the key up once for each member row they
 * read, so the key works its hash out once, and equal keys are shared: a lookup with an equal key from another query
 * is then the same object, and needs no comparison of the members (CWBA-456).
 */
final class ConstraintCacheKey {
  private static final Interner<ConstraintCacheKey> KEYS = Interners.newWeakInterner();

  private final List<Object> parts;
  private final int hash;

  private ConstraintCacheKey( List<Object> parts ) {
    this.parts = Collections.unmodifiableList( new ArrayList<Object>( parts ) );
    this.hash = this.parts.hashCode();
  }

  /** The shared key equal to these parts. The parts must not change afterwards. */
  static ConstraintCacheKey of( List<Object> parts ) {
    return KEYS.intern( new ConstraintCacheKey( parts ) );
  }

  List<Object> getParts() {
    return parts;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals( Object obj ) {
    if ( obj == this ) {
      return true;
    }
    if ( !( obj instanceof ConstraintCacheKey ) ) {
      return false;
    }
    ConstraintCacheKey that = (ConstraintCacheKey) obj;
    return hash == that.hash && parts.equals( that.parts );
  }

  @Override
  public String toString() {
    return parts.size() <= 10 ? parts.toString() : "ConstraintCacheKey(" + parts.size() + " parts)";
  }
}

// End ConstraintCacheKey.java
