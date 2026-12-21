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

import junit.framework.TestCase;
import mondrian.olap.Axis;
import mondrian.olap.Connection;
import mondrian.olap.DriverManager;
import mondrian.olap.Position;
import mondrian.olap.Result;
import mondrian.olap.Util;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * CWBA-456: a role that sees a hierarchy in part puts every member it may see into the key of its member lookups, and
 * the member caches look that key up once for each member row they read. The key must not be hashed or compared member
 * by member at every lookup: a NON EMPTY report on a large level took the square of the number of members.
 */
public class LimitedRoleLargeLevelTest extends TestCase {
  private static final int MEMBERS = 20000;
  private static final int GROUPS = MEMBERS / 10;
  private static final int HIDDEN = 5;
  private static final String REPORT =
    "SELECT {[Measures].[Amount]} ON COLUMNS, NON EMPTY Descendants([Big].[All Bigs], [Big].[Member]) ON ROWS FROM [Sales]";

  private static int databases;

  private String url;
  private java.sql.Connection db;

  /** An element that counts how often it is hashed and compared. */
  private static final class Counted {
    final int id;
    final AtomicInteger hashes;
    final AtomicInteger compares;

    Counted( int id, AtomicInteger hashes, AtomicInteger compares ) {
      this.id = id;
      this.hashes = hashes;
      this.compares = compares;
    }

    @Override
    public int hashCode() {
      hashes.incrementAndGet();
      return id;
    }

    @Override
    public boolean equals( Object obj ) {
      compares.incrementAndGet();
      return obj instanceof Counted && ( (Counted) obj ).id == id;
    }
  }

  /** The key's parts are hashed once, however often the key is looked up, and equal keys are one object. */
  public void testKeyIsHashedOnceAndShared() {
    AtomicInteger hashes = new AtomicInteger();
    AtomicInteger compares = new AtomicInteger();
    List<Object> parts = new ArrayList<Object>();
    List<Object> same = new ArrayList<Object>();
    for ( int i = 0; i < 1000; i++ ) {
      parts.add( new Counted( i, hashes, compares ) );
      same.add( new Counted( i, hashes, compares ) );
    }
    ConstraintCacheKey key = ConstraintCacheKey.of( parts );
    ConstraintCacheKey equal = ConstraintCacheKey.of( same );
    assertSame( key, equal );
    assertEquals( parts, key.getParts() );

    hashes.set( 0 );
    compares.set( 0 );
    Map<Object, String> cache = new HashMap<Object, String>();
    cache.put( Arrays.asList( "member 0", key ), "children" );
    for ( int i = 0; i < 1000; i++ ) {
      assertEquals( "children", cache.get( Arrays.asList( "member 0", ConstraintCacheKey.of( same ) ) ) );
    }
    // each of() hashes its new parts once and compares them with the shared key's once; the lookups themselves do neither
    assertEquals( 1000 * 1000, hashes.get() );
    assertEquals( 1000 * 1000, compares.get() );

    hashes.set( 0 );
    compares.set( 0 );
    for ( int i = 0; i < 1000; i++ ) {
      assertEquals( "children", cache.get( Arrays.asList( "member 0", key ) ) );
    }
    assertEquals( 0, hashes.get() );
    assertEquals( 0, compares.get() );

    same.set( 999, new Counted( 1000, hashes, compares ) );
    assertNotSame( key, ConstraintCacheKey.of( same ) );
    assertFalse( key.equals( ConstraintCacheKey.of( same ) ) );
  }

  /**
   * The limited role gets the full-access rows less the members it may not see, and its first run of the report isn't
   * many times slower than full access: it took 14 to 20 times as long before the key kept its hash.
   */
  public void testLimitedRoleOnALargeLevel() {
    Map<String, String> expected = rows( null );
    assertEquals( MEMBERS, expected.size() );
    for ( int i = 0; i < HIDDEN; i++ ) {
      assertNotNull( expected.remove( "G" + i * ( GROUPS / HIDDEN ) + " M0" ) );
    }
    clearCaches();
    assertEquals( expected, rows( "Limited" ) );

    // Compared with full access on the same machine, and one good attempt of three is enough, so that a slow or busy
    // machine doesn't fail it. The runs above have loaded the classes.
    StringBuilder times = new StringBuilder();
    for ( int attempt = 0; attempt < 3; attempt++ ) {
      long full = firstRun( null );
      long limited = firstRun( "Limited" );
      times.append( " limited " ).append( limited ).append( " ms, full access " ).append( full ).append( " ms;" );
      if ( limited < Math.max( 8 * full, 1500 ) ) {
        return;
      }
    }
    fail( "the limited role is too slow:" + times );
  }

  /** Milliseconds for the report with nothing cached. */
  private long firstRun( String roles ) {
    clearCaches();
    long start = System.nanoTime();
    rows( roles );
    return ( System.nanoTime() - start ) / 1000000;
  }

  @Override
  protected void setUp() throws Exception {
    // Mondrian keeps connections open in a pool, so each test has its own database
    url = "jdbc:hsqldb:mem:limitedlevel" + databases++;
    db = java.sql.DriverManager.getConnection( url, "sa", "" );
    sql( "create table B (BID int primary key, R varchar(5), G varchar(10), N varchar(20))", "create table BF (BID int, AMT int)" );
    db.setAutoCommit( false );
    try ( PreparedStatement member = db.prepareStatement( "insert into B values (?,?,?,?)" );
          PreparedStatement fact = db.prepareStatement( "insert into BF values (?,1)" ) ) {
      for ( int i = 0; i < MEMBERS; i++ ) {
        int g = i / 10;
        member.setInt( 1, i );
        member.setString( 2, "R" + g % 5 );
        member.setString( 3, "G" + g );
        member.setString( 4, "G" + g + " M" + i % 10 );
        member.addBatch();
        fact.setInt( 1, i );
        fact.addBatch();
      }
      member.executeBatch();
      fact.executeBatch();
    }
    db.commit();
    db.setAutoCommit( true );
    sql( "create index BF_BID on BF (BID)" );
    clearCaches();
  }

  @Override
  protected void tearDown() throws Exception {
    clearCaches();
    sql( "shutdown" );
  }

  private static String schema() {
    StringBuilder grants = new StringBuilder();
    for ( int r = 0; r < 5; r++ ) {
      grants.append( "<MemberGrant member='[Big].[R" + r + "]' access='all'/>" );
    }
    for ( int i = 0; i < HIDDEN; i++ ) {
      int g = i * ( GROUPS / HIDDEN );
      grants.append( "<MemberGrant member='[Big].[R" + g % 5 + "].[G" + g + "].[G" + g + " M0]' access='none'/>" );
    }
    return "<Schema name='Large'><Dimension name='Big'><Hierarchy hasAll='true' primaryKey='BID'><Table name='B'/>"
      + "<Level name='Region' column='R' uniqueMembers='true'/><Level name='Group' column='G' uniqueMembers='true'/>"
      + "<Level name='Member' column='N' uniqueMembers='true'/></Hierarchy></Dimension>"
      + "<Cube name='Sales'><Table name='BF'/><DimensionUsage name='Big' source='Big' foreignKey='BID'/>"
      + "<Measure name='Amount' column='AMT' aggregator='sum'/></Cube>"
      + "<Role name='Limited'><SchemaGrant access='all'><CubeGrant cube='Sales' access='all'>"
      + "<HierarchyGrant hierarchy='[Big]' access='custom' rollupPolicy='partial'>" + grants + "</HierarchyGrant>"
      + "</CubeGrant></SchemaGrant></Role></Schema>";
  }

  private Map<String, String> rows( String roles ) {
    Connection connection = connect( roles );
    try {
      Result result = connection.execute( connection.parseQuery( REPORT ) );
      Axis axis = result.getAxes()[ 1 ];
      Map<String, String> rows = new TreeMap<String, String>();
      int row = 0;
      for ( Position position : axis.getPositions() ) {
        rows.put( position.get( 0 ).getName(),
          String.valueOf( ( (Number) result.getCell( new int[] { 0, row++ } ).getValue() ).intValue() ) );
      }
      return rows;
    } finally {
      connection.close();
    }
  }

  private Connection connect( String roles ) {
    Util.PropertyList properties = new Util.PropertyList();
    properties.put( "Provider", "mondrian" );
    properties.put( RolapConnectionProperties.Jdbc.name(), url );
    properties.put( RolapConnectionProperties.JdbcUser.name(), "sa" );
    properties.put( RolapConnectionProperties.JdbcPassword.name(), "" );
    properties.put( RolapConnectionProperties.CatalogContent.name(), schema() );
    if ( roles != null ) {
      properties.put( RolapConnectionProperties.Role.name(), roles );
    }
    return DriverManager.getConnection( properties, null );
  }

  private void clearCaches() {
    Connection connection = connect( null );
    try {
      connection.getCacheControl( null ).flushSchemaCache();
    } finally {
      connection.close();
    }
  }

  private void sql( String... statements ) throws SQLException {
    try ( Statement statement = db.createStatement() ) {
      for ( String s : statements ) {
        statement.execute( s );
      }
    }
  }
}
