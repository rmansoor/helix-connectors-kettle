package com.crosswalkdata.helix.connectors.kettle.memkit;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectionSettings;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorSession;
import org.pentaho.helix.connector.spi.Namespace;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.ReadRequest;
import org.pentaho.helix.connector.spi.RowStream;
import org.pentaho.helix.connector.spi.Rows;
import org.pentaho.helix.connector.spi.SecretResolver;
import org.pentaho.helix.connector.spi.SourceConnector;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.spi.TableSchema;
import org.pentaho.helix.connector.spi.WriteMode;
import org.pentaho.helix.connector.spi.WriteRequest;
import org.pentaho.helix.connector.spi.WriteResult;

/**
 * A native connector for tests, loaded from its own jar in its own class loader: tables in memory, a "people" table to
 * start with; the connection's "store" setting names the store and its "token" secret must equal "s3cret-token".
 */
public class MemoryConnector implements SourceConnector {

  static final Map<String, Map<String, TableSchema>> SCHEMAS = new ConcurrentHashMap<>();
  static final Map<String, Map<String, List<Object[]>>> DATA = new ConcurrentHashMap<>();

  @Override
  public ConnectorSession open( ConnectionSettings settings, SecretResolver secrets, ConnectorContext context ) {
    if ( settings.values().keySet().stream().anyMatch( k -> k.startsWith( "HELIX_" ) ) ) {
      throw new ConnectorException( ConnectorException.Reason.CONFIG, "a Helix setting reached the connector" );
    }
    String store = settings.required( "store" );
    if ( !"s3cret-token".equals( secrets.secret( "token" ) ) ) {
      throw new ConnectorException( ConnectorException.Reason.AUTH, "the token is wrong" );
    }
    Map<String, TableSchema> schemas = SCHEMAS.computeIfAbsent( store, s -> new ConcurrentHashMap<>() );
    Map<String, List<Object[]>> data = DATA.computeIfAbsent( store, s -> new ConcurrentHashMap<>() );
    TableRef people = TableRef.of( "people" );
    schemas.computeIfAbsent( "people", t -> new TableSchema( people, List.of( Column.of( "id", PortableType.INTEGER ),
      Column.of( "name", PortableType.STRING ), Column.of( "born", PortableType.DATE ),
      new Column( "score", PortableType.DECIMAL, 6, 2, true ) ) ) );
    data.computeIfAbsent( "people", t -> new ArrayList<>( List.of(
      new Object[] { 1L, "Ada", LocalDate.of( 1815, 12, 10 ), new BigDecimal( "99.50" ) },
      new Object[] { 2L, "Alan", LocalDate.of( 1912, 6, 23 ), new BigDecimal( "88.25" ) },
      new Object[] { 3L, "Grace", LocalDate.of( 1906, 12, 9 ), null } ) ) );
    return new ConnectorSession() {
      @Override
      public void test() {
      }

      @Override
      public List<Namespace> namespaces() {
        return List.of( Namespace.DEFAULT );
      }

      @Override
      public List<TableRef> tables( Namespace namespace ) {
        return schemas.keySet().stream().sorted().map( TableRef::of ).toList();
      }

      @Override
      public TableSchema describe( TableRef table ) {
        TableSchema s = schemas.get( table.name() );
        if ( s == null ) {
          throw new ConnectorException( ConnectorException.Reason.NOT_FOUND, "no table " + table );
        }
        return s;
      }

      @Override
      public RowStream read( TableRef table, ReadRequest request ) {
        TableSchema s = describe( table );
        return Rows.apply( Rows.of( s, List.copyOf( data.get( table.name() ) ) ), request, context.maxRows() );
      }

      @Override
      public WriteResult write( TableRef table, WriteRequest request, RowStream rows ) {
        List<Object[]> got = new ArrayList<>();
        for ( Object[] r = rows.next(); r != null; r = rows.next() ) {
          got.add( r );
        }
        schemas.put( table.name(), new TableSchema( table, rows.schema().columns() ) );
        if ( request.mode() == WriteMode.REPLACE || !data.containsKey( table.name() ) ) {
          data.put( table.name(), new ArrayList<>( got ) );
        } else if ( request.mode() == WriteMode.APPEND ) {
          data.get( table.name() ).addAll( got );
        } else {
          throw new ConnectorException( ConnectorException.Reason.UNSUPPORTED, "no upsert here" );
        }
        return new WriteResult( got.size() );
      }

      @Override
      public void close() {
      }
    };
  }
}
