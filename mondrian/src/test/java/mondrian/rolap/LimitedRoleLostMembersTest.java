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
import mondrian.olap.CacheControl;
import mondrian.olap.Connection;
import mondrian.olap.Cube;
import mondrian.olap.DriverManager;
import mondrian.olap.MondrianProperties;
import mondrian.olap.Position;
import mondrian.olap.Result;
import mondrian.olap.Util;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * With mondrian.rolap.ignoreInvalidMembers, a role's grants on members that don't exist are ignored. When that leaves a
 * hierarchy without the members its limits depend on, the role must lose the cube, not only the hierarchy: without the
 * hierarchy, the cube's figures count everything.
 */
public class LimitedRoleLostMembersTest extends TestCase {
  private static final String[] POLICIES = { "full", "partial", "hidden" };
  private static final String TOTAL = "[Markets].[All Marketss]";
  private static final String COUNTRIES = "[Markets].[Country].Members";

  private static int databases;

  private final MondrianProperties properties = MondrianProperties.instance();
  private boolean ignoreInvalidMembers;
  private String url;
  private java.sql.Connection db;
  private String roles = "";

  @Override
  protected void setUp() throws Exception {
    ignoreInvalidMembers = properties.IgnoreInvalidMembers.get();
    properties.IgnoreInvalidMembers.set( true );
    // Mondrian keeps connections open in a pool, so each test has its own database
    url = "jdbc:hsqldb:mem:lostmembers" + databases++;
    db = java.sql.DriverManager.getConnection( url, "sa", "" );
    sql( "create table M (MID int, T varchar(20), C varchar(20))", "create table P (PID int, L varchar(20))",
      "create table F (MID int, PID int, AMT int)", "create table G (MID int, PID int, COST int)",
      "insert into M values (1,'EMEA','France'),(2,'EMEA','Spain'),(3,'EMEA','Italy'),(4,'NA','USA'),(5,'NA','Canada')",
      "insert into P values (1,'Cars'),(2,'Planes')",
      "insert into F values (1,1,10),(2,1,20),(3,2,30),(4,1,300),(4,2,500),(5,1,100)",
      "insert into G values (1,1,1),(4,1,2),(5,2,4)" );
  }

  @Override
  protected void tearDown() throws Exception {
    properties.IgnoreInvalidMembers.set( ignoreInvalidMembers );
    roles = "";
    flushSchema();
    sql( "shutdown" );
  }

  /** Every member is gone: granted, hidden, on one level or on two. */
  public void testAllMembersMissing() {
    String[] grants = {
      all( "[NA].[Mexico]" ), all( "[APAC]" ), all( "[NA].[Mexico]" ) + all( "[APAC].[Japan]" ),
      none( "[NA].[Mexico]" ), none( "[APAC]" ), none( "[APAC]" ) + none( "[NA].[Mexico]" ),
      all( "[APAC]" ) + none( "[APAC].[Japan]" ), none( "[APAC]" ) + all( "[APAC].[Japan]" ) };
    for ( String policy : POLICIES ) {
      for ( String grant : grants ) {
        for ( String schemaAccess : new String[] { "none", "all", "all_dimensions" } ) {
          for ( String cubeAccess : new String[] { "all", "custom" } ) {
            schema( role( "Broken", schemaAccess, cube( "Sales", cubeAccess, markets( policy, grant ) ) ) );
            assertRefused( "Broken", "Sales" );
            assertUnlimited( null );
          }
        }
      }
    }
  }

  /** What is left of the grants still limits the role. */
  public void testSomeMembersMissing() {
    schema( role( "Usa", "none", cube( "Sales", "all", markets( "partial", all( "[NA].[Mexico]" ) + all( "[NA].[USA]" ) ) ) )
      + role( "Territory", "none", cube( "Sales", "all", markets( "partial", all( "[NA].[Mexico]" ) + all( "[EMEA]" ) + none( "[EMEA].[Norway]" ) ) ) )
      + role( "NoCanada", "none", cube( "Sales", "all", markets( "partial", none( "[NA].[Mexico]" ) + none( "[NA].[Canada]" ) ) ) )
      + role( "HiddenTotals", "none", cube( "Sales", "all", markets( "hidden", all( "[NA].[Mexico]" ) + all( "[NA].[USA]" ) ) ) ) );
    assertEquals( "{USA=800}", ask( "Usa", "Sales", COUNTRIES ) );
    assertEquals( "{All Marketss=800}", ask( "Usa", "Sales", TOTAL ) );
    assertEquals( "{Cars=300, Planes=500}", ask( "Usa", "Sales", "[Product].[Line].Members" ) );
    assertEquals( "{France=10, Italy=30, Spain=20}", ask( "Territory", "Sales", COUNTRIES ) );
    assertEquals( "{All Marketss=60}", ask( "Territory", "Sales", TOTAL ) );
    assertEquals( "{France=10, Italy=30, Spain=20, USA=800}", ask( "NoCanada", "Sales", COUNTRIES ) );
    assertEquals( "{All Marketss=860}", ask( "NoCanada", "Sales", TOTAL ) );
    assertEquals( "{USA=800}", ask( "HiddenTotals", "Sales", COUNTRIES ) );
    assertEquals( "{All Marketss=null}", ask( "HiddenTotals", "Sales", TOTAL ) );
    assertUnlimited( null );
  }

  /** The members it may see are gone, one it may not see is left: it must not get everything else. */
  public void testGrantedMembersMissingAndAHiddenOneLeft() {
    for ( String policy : POLICIES ) {
      schema( role( "Broken", "none", cube( "Sales", "all", markets( policy, all( "[NA].[Mexico]" ) + none( "[NA].[Canada]" ) ) ) ) );
      assertRefused( "Broken", "Sales" );
    }
  }

  /** The other grants of a refused cube don't matter, whatever their order; the role keeps its other cubes. */
  public void testOtherGrantsOfTheRole() {
    String lost = markets( "partial", all( "[NA].[Mexico]" ) );
    String cars = products( "partial", "<MemberGrant member='[Product].[Cars]' access='all'/>" );
    for ( String grants : new String[] { lost + cars, cars + lost } ) {
      schema( role( "Broken", "none", cube( "Sales", "all", grants ) + cube( "Costs", "all", markets( "partial", all( "[NA].[USA]" ) ) ) ) );
      assertRefused( "Broken", "Sales" );
      assertEquals( "{All Marketss=2}", ask( "Broken", "Costs", TOTAL ) );
    }
    // granting the cube again doesn't open it
    schema( role( "Broken", "none", cube( "Sales", "all", lost ) + cube( "Sales", "all", "" ) ) );
    assertRefused( "Broken", "Sales" );
  }

  /** A user with a broken role and a good one gets what the good one gives, in every order and also as one role. */
  public void testSeveralRoles() {
    String cars = products( "partial", "<MemberGrant member='[Product].[Cars]' access='all'/>" );
    for ( String policy : POLICIES ) {
      for ( String schemaAccess : new String[] { "none", "all" } ) {
        schema( role( "Broken", schemaAccess, cube( "Sales", "all", markets( policy, all( "[NA].[Mexico]" ) ) ) )
          + role( "Broken2", "none", cube( "Sales", "all", markets( policy, none( "[APAC]" ) ) ) )
          + role( "UsaCars", "none", cube( "Sales", "custom", markets( "partial", all( "[NA].[USA]" ) ) + cars ) )
          + role( "Open", "none", cube( "Sales", "all", "" ) )
          + "<Role name='BrokenFirst'><Union><RoleUsage roleName='Broken'/><RoleUsage roleName='UsaCars'/></Union></Role>"
          + "<Role name='BrokenBoth'><Union><RoleUsage roleName='Broken'/><RoleUsage roleName='Broken2'/></Union></Role>" );
        for ( String good : new String[] { "UsaCars", "UsaCars,Broken", "Broken,UsaCars", "Broken,UsaCars,Broken2", "BrokenFirst",
          "BrokenBoth,UsaCars", "BrokenFirst,Broken2", "UsaCars,Broken,Broken2,BrokenFirst,BrokenBoth,UsaCars,UsaCars,UsaCars" } ) {
          assertEquals( good, "{USA=300}", ask( good, "Sales", COUNTRIES ) );
          assertEquals( good, "{All Marketss=300}", ask( good, "Sales", TOTAL ) );
          assertEquals( good, "{Cars=300}", ask( good, "Sales", "[Product].[Line].Members" ) );
          assertEquals( good, "{All Products=300}", ask( good, "Sales", "[Product].[All Products]" ) );
        }
        assertUnlimited( "Open" );
        assertUnlimited( "Broken,Open" );
        assertRefused( "Broken,Broken2", "Sales" );
        assertRefused( "BrokenBoth", "Sales" );
      }
    }
  }

  /** A virtual cube and the cubes below it have grants of their own. */
  public void testVirtualCubes() {
    String lost = markets( "partial", all( "[NA].[Mexico]" ) );
    String usa = markets( "partial", all( "[NA].[USA]" ) );
    schema( role( "BrokenVirtual", "none", cube( "Both", "all", lost ) + cube( "Sales", "all", usa ) )
      + role( "BrokenBase", "none", cube( "Both", "all", usa ) + cube( "Sales", "all", lost ) )
      + role( "Usa", "none", cube( "Both", "all", usa ) ) );
    assertRefused( "BrokenVirtual", "Both" );
    assertEquals( "{All Marketss=800}", ask( "BrokenVirtual", "Sales", TOTAL ) );
    assertRefused( "BrokenBase", "Sales" );
    for ( String good : new String[] { "Usa", "BrokenBase", "BrokenVirtual,Usa", "Usa,BrokenVirtual", "BrokenBase,Usa" } ) {
      assertEquals( good, "{USA=800}", ask( good, "Both", COUNTRIES ) );
      assertEquals( good, "{All Marketss=800}", ask( good, "Both", TOTAL ) );
      assertEquals( good, "{Cost=2}", rows( good, "SELECT {" + TOTAL + "} ON COLUMNS, {[Measures].[Cost]} ON ROWS FROM [Both]" ).toString() );
    }
    assertEquals( "{All Marketss=960}", ask( null, "Both", TOTAL ) );
  }

  /** Looking for a member that is missing must not hide those that are there, for this role or the next. */
  public void testAMissingMemberDoesNotHideOthers() {
    for ( String cube : new String[] { "Sales", "Both" } ) {
      for ( String missing : new String[] { "[NA].[Mexico]", "[APAC]", "[APAC].[Japan]", "[NA].[Mexico].[Cancun]" } ) {
        schema( role( "Broken", "none", cube( cube, "all", markets( "partial", all( missing ) ) ) )
          + role( "Usa", "none", cube( cube, "all", markets( "partial", all( "[NA].[USA]" ) ) ) )
          + role( "Mixed", "none", cube( cube, "all", markets( "partial", all( missing ) + all( "[NA].[USA]" ) + none( missing ) + all( "[EMEA].[Italy]" ) ) ) )
          + role( "NoCanada", "none", cube( cube, "all", markets( "partial", none( missing ) + none( "[NA].[Canada]" ) ) ) ) );
        String when = cube + " without " + missing;
        assertRefused( "Broken", cube );
        assertEquals( when, "{All Marketss=800}", ask( "Usa", cube, TOTAL ) );
        assertEquals( when, "{All Marketss=830}", ask( "Mixed", cube, TOTAL ) );
        assertEquals( when, "{Italy=30, USA=800}", ask( "Mixed", cube, COUNTRIES ) );
        assertEquals( when, "{All Marketss=860}", ask( "NoCanada", cube, TOTAL ) );
        assertEquals( when, "{All Marketss=960}", ask( null, cube, TOTAL ) );
      }
    }
  }

  /** Measures are members too. */
  public void testMissingMeasures() {
    String none = "<MemberGrant member='[Measures].[Profit]' access='all'/>";
    String some = none + "<MemberGrant member='[Measures].[Amount]' access='all'/>";
    schema( role( "Broken", "none", cube( "Sales", "all", "<HierarchyGrant hierarchy='[Measures]' access='custom'>" + none + "</HierarchyGrant>" ) )
      + role( "Amount", "none", cube( "Sales", "all", "<HierarchyGrant hierarchy='[Measures]' access='custom'>" + some + "</HierarchyGrant>" ) ) );
    assertRefused( "Broken", "Sales" );
    assertUnlimited( "Amount" );
    assertUnlimited( "Broken,Amount" );
    assertUnlimited( null );
  }

  /** Custom access that lists no members isn't a limit that was lost. */
  public void testNoMemberGrants() {
    schema( role( "Custom", "none", cube( "Sales", "all", markets( "partial", "" ) ) ) );
    assertUnlimited( "Custom" );
  }

  /** One line for each grant that misses members, when the model is loaded and not again with every question. */
  public void testLogsOncePerLoad() {
    List<String> lines = new ArrayList<>();
    AbstractAppender appender = new AbstractAppender( "lost", null, null, true, Property.EMPTY_ARRAY ) {
      @Override
      public void append( LogEvent event ) {
        if ( event.getLevel().isMoreSpecificThan( Level.ERROR ) ) {
          lines.add( event.getMessage().getFormattedMessage() );
        }
      }
    };
    appender.start();
    Logger logger = (Logger) LogManager.getLogger( RolapSchema.class );
    logger.addAppender( appender );
    try {
      schema( role( "Broken", "none", cube( "Sales", "all", markets( "partial", none( "[NA].[Mexico]" ) + none( "[APAC]" ) ) ) )
        + role( "Usa", "none", cube( "Costs", "all", markets( "partial", all( "[NA].[Mexico]" ) + all( "[NA].[USA]" ) ) ) ) );
      ask( null, "Sales", TOTAL );
      ask( "Usa", "Costs", TOTAL );
      ask( "Usa", "Costs", COUNTRIES );
      assertRefused( "Broken", "Sales" );
      assertRefused( "Broken", "Sales" );
      assertEquals( Arrays.asList(
        "Role 'Broken', cube 'Sales', hierarchy '[Markets]': the role can't use this cube, because the members that limit it don't exist: "
          + "[[Markets].[NA].[Mexico], [Markets].[APAC]]",
        "Role 'Usa', cube 'Costs', hierarchy '[Markets]': the role works without its grants on members that don't exist: "
          + "[[Markets].[NA].[Mexico]]" ), lines );
    } finally {
      logger.removeAppender( appender );
    }
  }

  /** The member goes while the role's results are cached. */
  public void testMemberDisappearsAfterTheRoleRan() throws SQLException {
    for ( String policy : POLICIES ) {
      schema( role( "Italy", "none", cube( "Sales", "all", markets( policy, all( "[EMEA].[Italy]" ) ) ) ) );
      String before = ask( "Italy", "Sales", TOTAL );
      assertEquals( "{Italy=30}", ask( "Italy", "Sales", COUNTRIES ) );
      assertUnlimited( null );
      sql( "delete from F where MID = 3", "delete from M where MID = 3" );
      // as cached: the model isn't loaded again yet
      assertEquals( before, ask( "Italy", "Sales", TOTAL ) );
      // new figures with the model as loaded: no more than before
      flushCells();
      if ( !"full".equals( policy ) ) {
        assertEquals( policy, "{All Marketss=null}", ask( "Italy", "Sales", TOTAL ) );
      }
      assertEquals( policy, "{Italy=null}", ask( "Italy", "Sales", COUNTRIES ) );
      // the model is loaded again
      flushSchema();
      assertEquals( "{All Marketss=930}", ask( null, "Sales", TOTAL ) );
      assertRefused( "Italy", "Sales" );
      // the member comes back
      sql( "insert into M values (3,'EMEA','Italy')", "insert into F values (3,2,30)" );
      flushSchema();
      assertEquals( before, ask( "Italy", "Sales", TOTAL ) );
      assertUnlimited( null );
    }
  }

  /** A hierarchy that the model's author hides on purpose isn't a limit on figures: the totals still count everything. */
  public void testAHierarchyHiddenOnPurpose() {
    schema( role( "NoMarkets", "none", cube( "Sales", "all", "<HierarchyGrant hierarchy='[Markets]' access='none'/>" ) ) );
    assertEquals( "{Cars=430, Planes=530}", ask( "NoMarkets", "Sales", "[Product].[Line].Members" ) );
  }

  /** Without the setting nothing changes: a missing member stops the model for everybody. */
  public void testWithoutIgnoringMissingMembers() {
    properties.IgnoreInvalidMembers.set( false );
    schema( role( "Broken", "none", cube( "Sales", "all", markets( "partial", all( "[NA].[Mexico]" ) ) ) ) );
    try {
      ask( null, "Sales", TOTAL );
    } catch ( RuntimeException e ) {
      return;
    } finally {
      roles = "";
    }
    fail( "the model must not load" );
  }

  private void assertUnlimited( String role ) {
    assertEquals( "{Canada=100, France=10, Italy=30, Spain=20, USA=800}", ask( role, "Sales", COUNTRIES ) );
    assertEquals( "{All Marketss=960}", ask( role, "Sales", TOTAL ) );
    assertEquals( "{Cars=430, Planes=530}", ask( role, "Sales", "[Product].[Line].Members" ) );
  }

  private void assertRefused( String role, String cube ) {
    Connection connection = connect( role );
    try {
      TreeSet<String> cubes = new TreeSet<>();
      for ( Cube c : connection.getSchemaReader().getCubes() ) {
        cubes.add( c.getName() );
      }
      assertFalse( role + " sees " + cubes + " with " + roles, cubes.contains( cube ) );
    } finally {
      connection.close();
    }
    String figures;
    try {
      figures = ask( role, cube, "[Product].[Line].Members" );
    } catch ( RuntimeException e ) {
      assertTrue( Util.getErrorMessage( e ), Util.getErrorMessage( e ).contains( "'" + cube + "' not found" ) );
      return;
    }
    fail( role + " gets " + figures + " with " + roles );
  }

  private void schema( String someRoles ) {
    roles = someRoles;
  }

  private static String all( String member ) {
    return "<MemberGrant member='[Markets]." + member + "' access='all'/>";
  }

  private static String none( String member ) {
    return "<MemberGrant member='[Markets]." + member + "' access='none'/>";
  }

  private static String markets( String policy, String grants ) {
    return "<HierarchyGrant hierarchy='[Markets]' access='custom' rollupPolicy='" + policy + "'>" + grants + "</HierarchyGrant>";
  }

  private static String products( String policy, String grants ) {
    return "<HierarchyGrant hierarchy='[Product]' access='custom' rollupPolicy='" + policy + "'>" + grants + "</HierarchyGrant>"
      + "<HierarchyGrant hierarchy='[Measures]' access='all'/>";
  }

  private static String cube( String name, String access, String grants ) {
    return "<CubeGrant cube='" + name + "' access='" + access + "'>" + grants + "</CubeGrant>";
  }

  private static String role( String name, String access, String cubes ) {
    return "<Role name='" + name + "'><SchemaGrant access='" + access + "'>" + cubes + "</SchemaGrant></Role>";
  }

  private String catalog() {
    String usages = "<DimensionUsage name='Markets' source='Markets' foreignKey='MID'/><DimensionUsage name='Product' source='Product' foreignKey='PID'/>";
    return "<Schema name='Lost'>"
      + "<Dimension name='Markets'><Hierarchy hasAll='true' primaryKey='MID'><Table name='M'/>"
      + "<Level name='Territory' column='T' uniqueMembers='true'/><Level name='Country' column='C' uniqueMembers='false'/></Hierarchy></Dimension>"
      + "<Dimension name='Product'><Hierarchy hasAll='true' primaryKey='PID'><Table name='P'/><Level name='Line' column='L' uniqueMembers='true'/></Hierarchy></Dimension>"
      + "<Cube name='Sales'><Table name='F'/>" + usages + "<Measure name='Amount' column='AMT' aggregator='sum'/></Cube>"
      + "<Cube name='Costs'><Table name='G'/>" + usages + "<Measure name='Cost' column='COST' aggregator='sum'/></Cube>"
      + "<VirtualCube name='Both' defaultMeasure='Amount'><VirtualCubeDimension name='Markets'/><VirtualCubeDimension name='Product'/>"
      + "<VirtualCubeMeasure cubeName='Sales' name='[Measures].[Amount]'/><VirtualCubeMeasure cubeName='Costs' name='[Measures].[Cost]'/></VirtualCube>"
      + roles + "</Schema>";
  }

  private String ask( String role, String cube, String set ) {
    return rows( role, "SELECT {[Measures].Members} ON COLUMNS, {" + set + "} ON ROWS FROM [" + cube + "]" ).toString();
  }

  private Map<String, String> rows( String role, String mdx ) {
    Connection connection = connect( role );
    try {
      Result result = connection.execute( connection.parseQuery( mdx ) );
      Map<String, String> rows = new TreeMap<>();
      int row = 0;
      for ( Position position : result.getAxes()[ 1 ].getPositions() ) {
        Object value = result.getCell( new int[] { 0, row++ } ).getValue();
        rows.put( position.get( 0 ).getName(), value instanceof Number ? "" + ( (Number) value ).intValue() : "null" );
      }
      return rows;
    } finally {
      connection.close();
    }
  }

  private Connection connect( String role ) {
    Util.PropertyList list = new Util.PropertyList();
    list.put( "Provider", "mondrian" );
    list.put( RolapConnectionProperties.Jdbc.name(), url );
    list.put( RolapConnectionProperties.JdbcUser.name(), "sa" );
    list.put( RolapConnectionProperties.JdbcPassword.name(), "" );
    list.put( RolapConnectionProperties.CatalogContent.name(), catalog() );
    if ( role != null ) {
      list.put( RolapConnectionProperties.Role.name(), role );
    }
    return DriverManager.getConnection( list, null );
  }

  private void flushSchema() {
    Connection connection = connect( null );
    try {
      connection.getCacheControl( null ).flushSchemaCache();
    } finally {
      connection.close();
    }
  }

  private void flushCells() {
    Connection connection = connect( null );
    try {
      CacheControl control = connection.getCacheControl( null );
      control.flush( control.createMeasuresRegion( connection.getSchema().lookupCube( "Sales", true ) ) );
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
