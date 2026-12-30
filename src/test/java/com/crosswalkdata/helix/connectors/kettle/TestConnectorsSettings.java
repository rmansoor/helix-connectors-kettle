package com.crosswalkdata.helix.connectors.kettle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import org.pentaho.di.core.database.DatabaseInterface;
import org.pentaho.di.core.database.DatabaseMeta;
import com.crosswalkdata.helix.connectors.kettle.types.ConnectorUrls;
import com.crosswalkdata.helix.connectors.kettle.types.PostgreSqlConnector;
import com.crosswalkdata.helix.connectors.kettle.types.SqlServerNativeConnector;
import org.pentaho.helix.plugins.connector.ConnectorReader;

/**
 * A connector's own settings always reach the driver, also when Kettle's own URL for the type is used: as connection
 * properties, from {@code HELIX_CONNECTOR.<name>}, the plain {@code <name>} the server saves, or the default.
 */
final class TestConnectorsSettings {

  private TestConnectorsSettings() {
  }

  private static ConnectorBinding binding( String id, String driver, String template, String prefix, String kettleType,
                                           String settings ) throws Exception {
    String json = """
      {"descriptorVersion":1,"id":"%s","name":"%s","description":"x","category":"database","kind":"jdbc",
       "jdbc":{"driverClass":"%s","urlTemplate":"%s","urlPrefixes":["%s"],"kettleType":"%s"},
       "driver":{"source":"bundled"},
       "properties":[{"name":"host","label":"Host","type":"string"},
                     {"name":"port","label":"Port","type":"int"},
                     {"name":"database","label":"Database","type":"string"},
                     {"name":"user","label":"User","type":"string"},
                     {"name":"password","label":"Password","type":"string","secret":true},
                     {"name":"token","label":"Token","type":"string","secret":true},
                     %s],
       "capabilities":["read"]}
      """.formatted( id, id, driver, template, prefix, kettleType, settings );
    return ConnectorBinding.of( ConnectorReader.read( new ByteArrayInputStream( json.getBytes( StandardCharsets.UTF_8 ) ),
      "test" ) );
  }

  private static DatabaseMeta meta( DatabaseInterface type, Properties attributes ) {
    type.setAttributes( attributes );
    type.setHostname( "db.example.com" );
    type.setDatabasePortNumberString( "5432" );
    type.setDatabaseName( "sales" );
    DatabaseMeta meta = new DatabaseMeta();
    meta.setDatabaseInterface( type );
    return meta;
  }

  static void check() throws Exception {
    // PostgreSQL: Kettle's own URL is used, and sslmode still reaches the driver
    PostgreSqlConnector pg = new PostgreSqlConnector();
    pg.setPluginId( "CONNECTOR_POSTGRESQL" );
    pg.bind( binding( "postgresql", "org.postgresql.Driver", "jdbc:postgresql://{host}:{port}/{database}",
      "jdbc:postgresql:", "POSTGRESQL",
      "{\"name\":\"sslmode\",\"label\":\"TLS\",\"type\":\"enum\",\"values\":[\"disable\",\"require\"],\"default\":\"require\"},"
        + "{\"name\":\"loginTimeout\",\"label\":\"Timeout\",\"type\":\"int\",\"default\":10},"
        + "{\"name\":\"currentSchema\",\"label\":\"Schema\",\"type\":\"string\"}" ) );
    Properties a = new Properties();
    a.setProperty( ConnectorUrls.SETTING_PREFIX + "sslmode", "disable" );
    a.setProperty( "token", "never-passed" );
    DatabaseMeta m = meta( pg, a );
    Properties p = m.getConnectionProperties();
    assertEquals( "disable", p.getProperty( "sslmode" ) );
    assertEquals( "10", p.getProperty( "loginTimeout" ), "a default reaches the driver too" );
    assertNull( p.getProperty( "currentSchema" ), "an empty setting without a default is left out" );
    assertNull( p.getProperty( "token" ), "secrets are never options" );
    assertNull( p.getProperty( "host" ) );
    String own = TestConnectors.own( m.getURL() );
    assertTrue( own.startsWith( "jdbc:postgresql://db.example.com:5432/sales" ), own );
    assertFalse( own.contains( "never-passed" ), own );

    // the connection's own Kettle option wins; no setting at all means the default
    Properties b = new Properties();
    b.setProperty( "EXTRA_OPTION_" + pg.getPluginId() + ".sslmode", "verify-full" );
    b.setProperty( ConnectorUrls.SETTING_PREFIX + "sslmode", "disable" );
    assertEquals( "verify-full", meta( pg, b ).getConnectionProperties().getProperty( "sslmode" ) );
    assertEquals( "require", meta( pg, new Properties() ).getConnectionProperties().getProperty( "sslmode" ) );

    // SQL Server: the plain attribute name, as the server saves its connections
    SqlServerNativeConnector ms = new SqlServerNativeConnector();
    ms.setPluginId( "CONNECTOR_SQLSERVER" );
    ms.bind( binding( "sqlserver", "com.microsoft.sqlserver.jdbc.SQLServerDriver",
      "jdbc:sqlserver://{host}:{port};databaseName={database}", "jdbc:sqlserver:", "MSSQLNATIVE",
      "{\"name\":\"encrypt\",\"label\":\"Encryption\",\"type\":\"enum\",\"values\":[\"true\",\"false\"],\"default\":\"true\"},"
        + "{\"name\":\"trustServerCertificate\",\"label\":\"Trust\",\"type\":\"bool\",\"default\":false}" ) );
    Properties c = new Properties();
    c.setProperty( "trustServerCertificate", "true" );
    DatabaseMeta sm = meta( ms, c );
    Properties sp = sm.getConnectionProperties();
    assertEquals( "true", sp.getProperty( "trustServerCertificate" ) );
    assertEquals( "true", sp.getProperty( "encrypt" ) );
    assertEquals( "false", meta( ms, new Properties() ).getConnectionProperties().getProperty( "trustServerCertificate" ) );
  }
}
