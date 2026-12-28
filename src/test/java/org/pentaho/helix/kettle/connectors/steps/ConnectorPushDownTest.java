package org.pentaho.helix.kettle.connectors.steps;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.Filter;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.spi.TableSchema;

/** CWDI-511: what a data service scan hands a "Connector input" read, and what it leaves to the engine. */
class ConnectorPushDownTest {

  static final TableSchema PEOPLE = new TableSchema( TableRef.of( "people" ), List.of(
    Column.of( "id", PortableType.INTEGER ), Column.of( "name", PortableType.STRING ),
    Column.of( "born", PortableType.DATE ), new Column( "score", PortableType.DECIMAL, 6, 2, true ),
    Column.of( "ratio", PortableType.DOUBLE ), Column.of( "active", PortableType.BOOLEAN ),
    Column.of( "seen", PortableType.TIMESTAMP ) ) );

  static ConnectorPushDown.Result of( String filters, String more ) {
    return ConnectorPushDown.of( "{\"step\":\"in\",\"kind\":\"CONNECTOR_INPUT\",\"columns\":[\"id\",\"born\"],"
      + "\"filters\":[" + filters + "]" + ( more == null ? ",\"limit\":null" : "," + more ) + "}", PEOPLE, List.of() );
  }

  @Test
  void valuesBecomeTheColumnsPortableTypesExactly() {
    ConnectorPushDown.Result r = of( "{\"column\":\"id\",\"op\":\"GE\",\"values\":[2]},"
      + "{\"column\":\"born\",\"op\":\"LT\",\"values\":[-20000]},"
      + "{\"column\":\"score\",\"op\":\"IN\",\"values\":[88.25,null,99]},"
      + "{\"column\":\"ratio\",\"op\":\"GT\",\"values\":[0.5]},"
      + "{\"column\":\"active\",\"op\":\"EQ\",\"values\":[true]},"
      + "{\"column\":\"name\",\"op\":\"IS_NOT_NULL\",\"values\":[]}", "\"limit\":10" );
    assertEquals( List.of(
      new Filter( "id", Filter.Op.GE, List.of( 2L ) ),
      new Filter( "born", Filter.Op.LT, List.of( LocalDate.ofEpochDay( -20000 ) ) ),
      new Filter( "score", Filter.Op.IN, List.of( new BigDecimal( "88.25" ), new BigDecimal( "99" ) ) ),
      new Filter( "ratio", Filter.Op.GT, List.of( 0.5 ) ),
      new Filter( "active", Filter.Op.EQ, List.of( true ) ),
      new Filter( "name", Filter.Op.IS_NOT_NULL, List.of() ) ), r.filters() );
    assertEquals( 10, r.limit() );
    assertEquals( List.of( "id", "born" ), r.columns(), "the table's order, only what the scan needs" );
    assertTrue( r.leftOut().isEmpty(), r.leftOut().toString() );
  }

  @Test
  void whatTheReadCantTakeExactlyIsLeftOutByNameWithoutValues() {
    ConnectorPushDown.Result r = of( "{\"op\":\"OR\",\"terms\":[{\"column\":\"id\",\"op\":\"EQ\",\"values\":[1]}]},"
      + "{\"column\":\"name\",\"op\":\"LIKE_PREFIX\",\"values\":[\"Secret\"]},"
      + "{\"column\":\"id\",\"op\":\"GT\",\"values\":[2.5]},"
      + "{\"column\":\"nope\",\"op\":\"EQ\",\"values\":[1]},"
      + "{\"column\":\"seen\",\"op\":\"GT\",\"values\":[\"2026-01-01\"]},"
      + "{\"column\":\"id\",\"op\":\"EQ\",\"values\":[null]}", null );
    assertTrue( r.filters().isEmpty(), r.filters().toString() );
    assertEquals( 6, r.leftOut().size(), r.leftOut().toString() );
    assertTrue( r.leftOut().get( 0 ).startsWith( "an OR filter" ) );
    assertTrue( r.leftOut().toString().contains( "id GT (a value doesn't fit the column's type INTEGER)" ) );
    assertTrue( !r.leftOut().toString().contains( "Secret" ), "values stay out of the notes" );
  }

  @Test
  void textGoesOverOnlyWhereTheSourcesCollationCanOnlyAddRows() {
    ConnectorPushDown.Result r = of( "{\"column\":\"name\",\"op\":\"EQ\",\"values\":[\"Ada\"]},"
      + "{\"column\":\"name\",\"op\":\"NE\",\"values\":[\"Alan\"]},"
      + "{\"column\":\"name\",\"op\":\"LT\",\"values\":[\"B\"]}", "\"limit\":5" );
    assertEquals( List.of( new Filter( "name", Filter.Op.EQ, List.of( "Ada" ) ) ), r.filters() );
    assertEquals( 0, r.limit(), "extra rows the engine drops would leave a counted limit short" );
    assertTrue( r.leftOut().stream().anyMatch( l -> l.startsWith( "name NE" ) ) );
    assertTrue( r.leftOut().stream().anyMatch( l -> l.startsWith( "name LT" ) ) );
    assertTrue( r.leftOut().stream().anyMatch( l -> l.startsWith( "the row limit" ) ) );
    // with a stop at the service step asked for, the same note tells the worker not to stop early
    ConnectorPushDown.Result s = of( "{\"column\":\"name\",\"op\":\"IN\",\"values\":[\"Ada\"]}",
      "\"limit\":null,\"stopAfter\":3" );
    assertTrue( s.leftOut().stream().anyMatch( l -> l.startsWith( "the row limit" ) ), s.leftOut().toString() );
    // without a limit, a text filter leaves nothing out
    assertTrue( of( "{\"column\":\"name\",\"op\":\"EQ\",\"values\":[\"Ada\"]}", null ).leftOut().isEmpty() );
  }

  @Test
  void theStepsOwnColumnListBoundsTheColumns() {
    ConnectorPushDown.Result r = ConnectorPushDown.of( "{\"columns\":[\"born\",\"id\",\"score\"],\"filters\":[]}",
      PEOPLE.project( List.of( "score", "id" ) ), List.of( "score", "id" ) );
    assertEquals( List.of( "score", "id" ), r.columns() );
    assertNull( ConnectorPushDown.of( "{\"columns\":[],\"filters\":[]}", PEOPLE, List.of() ).columns(),
      "no columns asked for: the step reads its own" );
  }
}
