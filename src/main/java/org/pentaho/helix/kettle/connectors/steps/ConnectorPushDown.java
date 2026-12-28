package org.pentaho.helix.kettle.connectors.steps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.Filter;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.TableSchema;

/**
 * A Helix Data Services scan's push-down for one "Connector input" read (CWDI-511): the columns to read, the filters
 * and a row limit, from the scan's JSON, turned into a connector {@link org.pentaho.helix.connector.spi.ReadRequest}.
 *
 * <p>A connector returns exactly the rows a request asks for (it pushes what it can to its source and filters the
 * rest itself), so every filter handed over here holds. A filter is handed over only when its values convert exactly
 * to the column's portable type; one that doesn't, an OR, a prefix match or an unknown column is left out and named
 * in {@link Result#leftOut()}. The data services engine applies the whole query to the rows anyway; what is left out
 * costs speed, never correctness. Values never appear in the notes.
 */
public final class ConnectorPushDown {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Set<Filter.Op> TEXT_UNSAFE = java.util.EnumSet.of( Filter.Op.NE, Filter.Op.LT, Filter.Op.LE,
    Filter.Op.GT, Filter.Op.GE );

  /**
   * What to read.
   *
   * @param columns the columns to read, in the step's order; null to keep the step's own
   * @param filters the filters, all of which the read applies
   * @param limit   the most rows, or 0
   * @param leftOut each part not handed over, without its values
   */
  public record Result( List<String> columns, List<Filter> filters, long limit, List<String> leftOut ) {
  }

  private ConnectorPushDown() {
  }

  /**
   * @param json        the scan's push-down: {@code {"columns": [...], "filters": [...], "limit": n}}
   * @param schema      the step's table, as the connector describes it (its columns as the step reads them)
   * @param stepColumns the step's own column list; empty for all
   */
  public static Result of( String json, TableSchema schema, List<String> stepColumns ) {
    JsonNode p;
    try {
      p = JSON.readTree( json );
    } catch ( IOException e ) {
      throw new IllegalArgumentException( "the push-down isn't valid JSON" );
    }
    Map<String, PortableType> types = new LinkedHashMap<>();
    for ( Column c : schema.columns() ) {
      types.put( c.name(), c.type() );
    }
    List<String> leftOut = new ArrayList<>();

    List<String> columns = null;
    JsonNode cols = p.path( "columns" );
    if ( cols.isArray() && cols.size() > 0 ) {
      Set<String> wanted = new LinkedHashSet<>();
      cols.forEach( c -> wanted.add( c.asText() ) );
      List<String> base = stepColumns.isEmpty() ? new ArrayList<>( types.keySet() ) : stepColumns;
      List<String> keep = base.stream().filter( wanted::contains ).toList();
      if ( !keep.isEmpty() ) {
        columns = keep;
      }
    }

    List<Filter> filters = new ArrayList<>();
    for ( JsonNode f : p.path( "filters" ) ) {
      String op = f.path( "op" ).asText( "" ).toUpperCase( Locale.ROOT );
      String column = f.path( "column" ).asText( null );
      if ( op.equals( "OR" ) ) {
        leftOut.add( "an OR filter (a connector read takes AND only)" );
        continue;
      }
      if ( column == null || !types.containsKey( column ) ) {
        leftOut.add( "a filter on " + ( column == null ? "no column" : column ) + " (not a column of the read)" );
        continue;
      }
      Filter.Op spi;
      try {
        spi = Filter.Op.valueOf( op );
      } catch ( IllegalArgumentException e ) {
        leftOut.add( column + " " + op + " (a connector read has no such filter)" );
        continue;
      }
      PortableType type = types.get( column );
      if ( type == PortableType.STRING && TEXT_UNSAFE.contains( spi ) ) {
        // A source may compare text by its own collation (case- or accent-insensitive): = and IN can then only
        // return more rows, which the engine drops, but <> and ranges can lose rows the engine would keep.
        leftOut.add( column + " " + op + " (text compared by the source's collation could lose rows)" );
        continue;
      }
      List<Object> values = new ArrayList<>();
      boolean fits = true;
      for ( JsonNode v : f.path( "values" ) ) {
        if ( v.isNull() ) {
          if ( spi == Filter.Op.IN ) {
            continue; // x IN (1, NULL) keeps the same rows as x IN (1)
          }
          fits = false;
          break;
        }
        Object converted = value( v, type );
        if ( converted == null ) {
          fits = false;
          break;
        }
        values.add( converted );
      }
      if ( !fits ) {
        leftOut.add( column + " " + op + " (a value doesn't fit the column's type " + type + ")" );
        continue;
      }
      try {
        filters.add( new Filter( column, spi, values ) );
      } catch ( IllegalArgumentException e ) {
        leftOut.add( column + " " + op + " (" + e.getMessage().replaceAll( "\\s+", " " ) + ")" );
      }
    }

    long limit = 0;
    JsonNode l = p.path( "limit" );
    if ( l.isIntegralNumber() && l.canConvertToLong() && l.longValue() > 0 ) {
      limit = l.longValue();
    }
    // A text filter may let more rows through (the source's collation); the engine drops them, so a limit counted
    // before that could leave the query short. Then no limit here, and none at the service step either: a part left
    // out tells the worker not to stop early.
    boolean textFilter = filters.stream().anyMatch( f -> types.get( f.column() ) == PortableType.STRING
      && ( f.op() == Filter.Op.EQ || f.op() == Filter.Op.IN ) );
    if ( textFilter && ( limit > 0 || p.path( "stopAfter" ).isIntegralNumber() ) ) {
      leftOut.add( "the row limit (a text filter compared by the source's collation may let extra rows through)" );
      limit = 0;
    }
    return new Result( columns, filters, limit, leftOut );
  }

  /**
   * A plan value as the column's portable type, exactly, or null. The plan's values are text, whole numbers,
   * decimals, dates as epoch days and booleans.
   */
  static Object value( JsonNode v, PortableType type ) {
    return switch ( type ) {
      case STRING -> v.isTextual() ? v.asText() : null;
      case INTEGER -> {
        if ( v.isIntegralNumber() && v.canConvertToLong() ) {
          yield v.longValue();
        }
        if ( v.isNumber() ) {
          try {
            yield v.decimalValue().longValueExact();
          } catch ( ArithmeticException e ) {
            yield null; // 2.5 on a whole-number column: the engine compares it
          }
        }
        yield null;
      }
      case DECIMAL -> v.isNumber() ? v.decimalValue() : null;
      case DOUBLE -> v.isNumber() ? v.doubleValue() : null;
      case BOOLEAN -> v.isBoolean() ? v.booleanValue() : null;
      case DATE -> v.isIntegralNumber() && v.canConvertToLong() ? LocalDate.ofEpochDay( v.longValue() ) : null;
      default -> null; // times, binary, JSON: not pushed
    };
  }
}
