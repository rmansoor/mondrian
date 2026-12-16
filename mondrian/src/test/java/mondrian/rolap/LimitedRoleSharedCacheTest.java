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

import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.TreeMap;

/**
 * Connections share their cube's members, whatever their roles. A role that sees a group in part, with rollup policy
 * 'partial' or 'hidden', has its own stand-in for that group, whose total is smaller. It must not end up in what the
 * connections share: totals were too small, or rows missing, after a limited role ran the report first.
 */
public class LimitedRoleSharedCacheTest extends TestCase {
  private static final int BIG_GROUPS = 1200;
  private static final int BIG_MEMBERS = 3;
  private static final int BIG_LIMITED = 40;

  /** Roles that see a group of the Markets in part, with a total of what they see. */
  private static final String[] LIMITED =
    { "Partial", "Hidden", "UsaOnly", "UsaOnly,CanadaOnly", "Both", "Partial,Hidden", "PartialTwice" };

  /** These load the children of a list of groups, not of one group. */
  private static final String[] LOADS = {
    "Intersect([Markets].[Country].Members, Descendants({[Markets].[NA]}, [Markets].[Country]))",
    "Descendants([Markets].[Territory].Members, [Markets].[Country])",
    "[Markets].Members" };

  private static final String CUSTOM = "<HierarchyGrant hierarchy='[Markets]' access='custom' rollupPolicy='";
  private static final String SCHEMA = "<Schema name='Limited'>"
    + "<Dimension name='Markets'><Hierarchy hasAll='true' primaryKey='MID'><Table name='M'/>"
    + "<Level name='Territory' column='T' uniqueMembers='true'/><Level name='Country' column='C' uniqueMembers='false'/></Hierarchy></Dimension>"
    + "<Dimension name='Product'><Hierarchy hasAll='true' primaryKey='PID'><Table name='P'/>"
    + "<Level name='Line' column='L' uniqueMembers='true'/></Hierarchy></Dimension>"
    + "<Cube name='Sales'><Table name='F'/><DimensionUsage name='Markets' source='Markets' foreignKey='MID'/>"
    + "<DimensionUsage name='Product' source='Product' foreignKey='PID'/><Measure name='Amount' column='AMT' aggregator='sum'/></Cube>"
    + role( "Partial", CUSTOM + "partial'>" + member( "[Markets].[EMEA]" ) + member( "[Markets].[NA].[USA]" ) + "</HierarchyGrant>" )
    + role( "Hidden", CUSTOM + "hidden'>" + member( "[Markets].[EMEA]" ) + member( "[Markets].[NA].[USA]" ) + "</HierarchyGrant>" )
    + role( "FullRollup", CUSTOM + "full'>" + member( "[Markets].[EMEA]" ) + member( "[Markets].[NA].[USA]" ) + "</HierarchyGrant>" )
    + role( "UsaOnly", CUSTOM + "partial'>" + member( "[Markets].[NA].[USA]" ) + "</HierarchyGrant>" )
    + role( "CanadaOnly", CUSTOM + "partial'>" + member( "[Markets].[NA].[Canada]" ) + "</HierarchyGrant>" )
    + role( "PartialTwice", CUSTOM + "partial'>" + member( "[Markets].[EMEA].[France]" ) + member( "[Markets].[NA].[USA]" ) + "</HierarchyGrant>" )
    + role( "NoProduct", "<HierarchyGrant hierarchy='[Product]' access='none'/>" )
    + "<Role name='Both'><Union><RoleUsage roleName='UsaOnly'/><RoleUsage roleName='CanadaOnly'/></Union></Role>"
    + "</Schema>";

  private static final String BIG_SCHEMA = "<Schema name='Big'>"
    + "<Dimension name='Big'><Hierarchy hasAll='true' primaryKey='BID'><Table name='B'/>"
    + "<Level name='Group' column='G' uniqueMembers='true'/><Level name='Member' column='N' uniqueMembers='true'/></Hierarchy></Dimension>"
    + "<Cube name='Sales'><Table name='BF'/><DimensionUsage name='Big' source='Big' foreignKey='BID'/>"
    + "<Measure name='Amount' column='AMT' aggregator='sum'/></Cube>"
    + "<Role name='BigLimited'><SchemaGrant access='all'><CubeGrant cube='Sales' access='all'>"
    + "<HierarchyGrant hierarchy='[Big]' access='custom' rollupPolicy='partial'>" + bigGrants() + "</HierarchyGrant></CubeGrant></SchemaGrant></Role>"
    + "</Schema>";

  private static int databases;

  private String url;
  private java.sql.Connection db;

  private static String role( String name, String grant ) {
    return "<Role name='" + name + "'><SchemaGrant access='all'><CubeGrant cube='Sales' access='all'>" + grant + "</CubeGrant></SchemaGrant></Role>";
  }

  private static String member( String name ) {
    return "<MemberGrant member='" + name + "' access='all'/>";
  }

  /** The first member of some groups. */
  private static String bigGrants() {
    StringBuilder grants = new StringBuilder();
    for ( int g = 0; g < BIG_GROUPS; g += BIG_GROUPS / BIG_LIMITED ) {
      grants.append( member( "[Big].[G" + g + "].[G" + g + " M0]" ) );
    }
    return grants.toString();
  }

  @Override
  protected void setUp() throws Exception {
    // Mondrian keeps connections open in a pool, so each test has its own database
    url = "jdbc:hsqldb:mem:limitedrole" + databases++;
    db = java.sql.DriverManager.getConnection( url, "sa", "" );
    sql( "create table M (MID int, T varchar(20), C varchar(20))", "create table P (PID int, L varchar(20))",
      "create table F (MID int, PID int, AMT int)", "create table B (BID int primary key, G varchar(20), N varchar(20))",
      "create table BF (BID int, AMT int)",
      "insert into M values (1,'EMEA','France'),(2,'EMEA','Spain'),(3,'EMEA','Italy'),(4,'NA','USA'),(5,'NA','Canada')",
      "insert into P values (1,'Cars'),(2,'Planes')",
      "insert into F values (1,1,10),(2,1,20),(3,2,30),(4,1,300),(4,2,500),(5,1,100)" );
    clearCaches();
  }

  @Override
  protected void tearDown() throws Exception {
    clearCaches();
    sql( "shutdown" );
  }

  public void testFullAccessAfterALimitedRole() {
    for ( String limited : LIMITED ) {
      for ( String load : LOADS ) {
        clearCaches();
        ask( limited, load );
        // a role that is limited elsewhere sees all of these members too
        for ( String full : new String[] { null, "NoProduct" } ) {
          String when = "role " + full + " after " + limited + " ran " + load + ": ";
          assertEquals( when, "{Canada=100, USA=800}", ask( full, "[Markets].[NA].Children" ) );
          assertEquals( when, "{EMEA=60, NA=900}", ask( full, "[Markets].[Territory].Members" ) );
          assertEquals( when, "{Canada=100, France=10, Italy=30, Spain=20, USA=800}",
            ask( full, "Descendants({[Markets].[EMEA], [Markets].[NA]}, [Markets].[Country])" ) );
          assertEquals( when, "{Canada=900, USA=900}", askParents( full, "[Markets].[NA].Children" ) );
        }
      }
    }
  }

  public void testFullRollupAfterALimitedRole() {
    for ( String limited : LIMITED ) {
      for ( String load : LOADS ) {
        clearCaches();
        ask( limited, load );
        String when = "after " + limited + " ran " + load + ": ";
        assertEquals( when, "{USA=800}", ask( "FullRollup", "[Markets].[NA].Children" ) );
        assertEquals( when, "{USA=900}", askParents( "FullRollup", "[Markets].[NA].Children" ) );
        assertEquals( when, "{EMEA=60, NA=900}", ask( "FullRollup", "[Markets].[Territory].Members" ) );
      }
    }
  }

  /** The limited roles keep their own totals, also when another user ran the report first. */
  public void testLimitedRolesKeepTheirTotals() {
    for ( String first : new String[] { null, "FullRollup", "Partial", "CanadaOnly" } ) {
      for ( String load : LOADS ) {
        clearCaches();
        ask( first, load );
        String when = "after " + first + " ran " + load + ": ";
        for ( String limited : new String[] { "Partial", "Hidden" } ) {
          ask( limited, load );
          assertEquals( when, "{USA=800}", ask( limited, "[Markets].[NA].Children" ) );
        }
        assertEquals( when, "{EMEA=60, NA=800}", ask( "Partial", "[Markets].[Territory].Members" ) );
        assertEquals( when, "{EMEA=10, NA=800}", ask( "PartialTwice", "[Markets].[Territory].Members" ) );
        assertEquals( when, "{NA=800}", ask( "UsaOnly", "[Markets].[Territory].Members" ) );
        assertEquals( when, "{Canada=100, USA=800}", ask( "Both", "Descendants({[Markets].[NA]}, [Markets].[Country])" ) );
      }
    }
  }

  /** More groups than fit in one SQL list of values, some of them seen in part. */
  public void testManyGroups() throws SQLException {
    StringBuilder members = new StringBuilder();
    StringBuilder facts = new StringBuilder();
    for ( int i = 0; i < BIG_GROUPS * BIG_MEMBERS; i++ ) {
      int g = i / BIG_MEMBERS;
      members.append( i == 0 ? "" : "," ).append( "(" + i + ",'G" + g + "','G" + g + " M" + i % BIG_MEMBERS + "')" );
      facts.append( i == 0 ? "" : "," ).append( "(" + i + ",1)" );
    }
    sql( "insert into B values " + members, "insert into BF values " + facts );
    String load = "Descendants([Big].[Group].Members, [Big].[Member])";
    assertEquals( BIG_LIMITED, rows( BIG_SCHEMA, "BigLimited", amounts( load ) ).size() );
    Map<String, String> all = rows( BIG_SCHEMA, null, amounts( load ) );
    assertEquals( BIG_GROUPS * BIG_MEMBERS, all.size() );
    Map<String, String> groups = rows( BIG_SCHEMA, null, amounts( "[Big].[Group].Members" ) );
    assertEquals( BIG_GROUPS, groups.size() );
    for ( String total : groups.values() ) {
      assertEquals( "" + BIG_MEMBERS, total );
    }
  }

  private String ask( String roles, String set ) {
    return rows( SCHEMA, roles, amounts( set ) ).toString();
  }

  private String askParents( String roles, String set ) {
    return rows( SCHEMA, roles, "WITH MEMBER [Measures].[Parent] AS ([Markets].CurrentMember.Parent, [Measures].[Amount]) "
      + "SELECT {[Measures].[Parent]} ON COLUMNS, " + set + " ON ROWS FROM [Sales]" ).toString();
  }

  private static String amounts( String set ) {
    return "SELECT {[Measures].[Amount]} ON COLUMNS, NON EMPTY " + set + " ON ROWS FROM [Sales]";
  }

  private Map<String, String> rows( String schema, String roles, String mdx ) {
    Connection connection = connect( schema, roles );
    try {
      Result result = connection.execute( connection.parseQuery( mdx ) );
      Axis axis = result.getAxes()[ 1 ];
      Map<String, String> rows = new TreeMap<>();
      int row = 0;
      for ( Position position : axis.getPositions() ) {
        rows.put( position.get( 0 ).getName(), String.valueOf( ( (Number) result.getCell( new int[] { 0, row++ } ).getValue() ).intValue() ) );
      }
      return rows;
    } finally {
      connection.close();
    }
  }

  private Connection connect( String schema, String roles ) {
    Util.PropertyList properties = new Util.PropertyList();
    properties.put( "Provider", "mondrian" );
    properties.put( RolapConnectionProperties.Jdbc.name(), url );
    properties.put( RolapConnectionProperties.JdbcUser.name(), "sa" );
    properties.put( RolapConnectionProperties.JdbcPassword.name(), "" );
    properties.put( RolapConnectionProperties.CatalogContent.name(), schema );
    if ( roles != null ) {
      properties.put( RolapConnectionProperties.Role.name(), roles );
    }
    return DriverManager.getConnection( properties, null );
  }

  private void clearCaches() {
    Connection connection = connect( SCHEMA, null );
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
