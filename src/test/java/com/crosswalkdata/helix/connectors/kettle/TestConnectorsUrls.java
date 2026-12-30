package com.crosswalkdata.helix.connectors.kettle;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import com.crosswalkdata.helix.connectors.kettle.types.ConnectorUrls;
import com.crosswalkdata.helix.connectors.kettle.types.GenericConnector;
import com.crosswalkdata.helix.connectors.kettle.types.PostgreSqlConnector;
import org.pentaho.helix.plugins.connector.ConnectorReader;

/** The URL rules: Kettle's URL when the driver accepts it, else the connector's template filled from the connection. */
final class TestConnectorsUrls {

  private TestConnectorsUrls() {
  }

  static ConnectorBinding binding( String prefix, String kettleType ) throws Exception {
    String json = """
      {"descriptorVersion":1,"id":"pgx","name":"PGX","description":"x","category":"database","kind":"jdbc",
       "jdbc":{"driverClass":"org.example.Driver","urlTemplate":"%s//{host}:{port}/{database}?app={app}",
               "urlPrefixes":["%s"],"kettleType":"%s"},
       "driver":{"source":"bundled"},
       "properties":[{"name":"host","label":"Host","type":"string"},
                     {"name":"port","label":"Port","type":"int","default":5432},
                     {"name":"database","label":"Database","type":"string"},
                     {"name":"app","label":"Application","type":"string","default":"helix"}],
       "capabilities":["read"]}
      """.formatted( prefix, prefix, kettleType );
    return ConnectorBinding.of( ConnectorReader.read( new ByteArrayInputStream( json.getBytes( StandardCharsets.UTF_8 ) ),
      "test" ) );
  }

  static void check() throws Exception {
    // Kettle's own PostgreSQL URL, when the connector's driver takes it
    PostgreSqlConnector pg = new PostgreSqlConnector();
    pg.bind( binding( "jdbc:postgresql:", "POSTGRESQL" ) );
    assertEquals( "jdbc:postgresql://db.example.com:5433/sales", TestConnectors.own( pg.getURL( "db.example.com", "5433", "sales" ) ) );

    // a driver with prefixes of its own: the connector's template, defaults filled in, other settings from attributes
    PostgreSqlConnector other = new PostgreSqlConnector();
    other.bind( binding( "jdbc:pgx:", "POSTGRESQL" ) );
    assertEquals( "jdbc:pgx://db.example.com:5432/sales?app=helix", TestConnectors.own( other.getURL( "db.example.com", "", "sales" ) ) );
    Properties attrs = new Properties();
    attrs.setProperty( ConnectorUrls.SETTING_PREFIX + "app", "reports" );
    other.setAttributes( attrs );
    assertEquals( "jdbc:pgx://db.example.com:5432/sales?app=reports", TestConnectors.own( other.getURL( "db.example.com", "", "sales" ) ) );

    GenericConnector g = new GenericConnector();
    g.bind( binding( "jdbc:pgx:", "GENERIC" ) );
    assertEquals( "jdbc:pgx://h:1/d?app=helix", TestConnectors.own( g.getURL( "h", "1", "d" ) ) );
    assertEquals( "org.example.Driver", g.getDriverClass() );
  }
}
