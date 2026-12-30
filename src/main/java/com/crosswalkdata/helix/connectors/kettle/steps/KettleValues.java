package com.crosswalkdata.helix.connectors.kettle.steps;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import org.pentaho.di.core.exception.KettleValueException;
import org.pentaho.di.core.row.RowMetaInterface;
import org.pentaho.di.core.row.ValueMetaInterface;
import org.pentaho.di.core.row.value.ValueMetaBigNumber;
import org.pentaho.di.core.row.value.ValueMetaBinary;
import org.pentaho.di.core.row.value.ValueMetaBoolean;
import org.pentaho.di.core.row.value.ValueMetaDate;
import org.pentaho.di.core.row.value.ValueMetaInteger;
import org.pentaho.di.core.row.value.ValueMetaNumber;
import org.pentaho.di.core.row.value.ValueMetaString;
import org.pentaho.di.core.row.value.ValueMetaTimestamp;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.PortableType;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.spi.TableSchema;

/** Kettle's values and the connectors' portable types, both ways (CWBA-624e). */
final class KettleValues {

  private KettleValues() {
  }

  /** The Kettle field for a connector's column. */
  /**
   * The connection a Connector step names: {@code <connector_connection>}, or for steps saved before CWBA-624f
   * {@code <connection>}. Saving again writes the new tag.
   */
  static String connectionTag( org.w3c.dom.Node step ) {
    String c = org.pentaho.di.core.xml.XMLHandler.getTagValue( step, "connector_connection" );
    return c != null ? c : org.pentaho.di.core.xml.XMLHandler.getTagValue( step, "connection" );
  }

  /** The conversion mask of a Kettle Date field that holds a day (a connector's DATE). */
  static final String DAY = "yyyy-MM-dd";

  static ValueMetaInterface field( Column c, String origin ) {
    ValueMetaInterface v = switch ( c.type() ) {
      case STRING, JSON -> new ValueMetaString( c.name() );
      case INTEGER -> new ValueMetaInteger( c.name() );
      case DECIMAL -> new ValueMetaBigNumber( c.name() );
      case DOUBLE -> new ValueMetaNumber( c.name() );
      case BOOLEAN -> new ValueMetaBoolean( c.name() );
      case DATE -> {
        // Kettle has one Date type: the mask marks a day without a time, so Connector output writes it back as DATE
        ValueMetaDate d = new ValueMetaDate( c.name() );
        d.setConversionMask( DAY );
        yield d;
      }
      case TIMESTAMP, TIMESTAMP_TZ -> new ValueMetaTimestamp( c.name() );
      case BINARY -> new ValueMetaBinary( c.name() );
    };
    if ( c.precision() > 0 ) {
      v.setLength( c.precision(), c.scale() );
    }
    v.setOrigin( origin );
    return v;
  }

  /** A connector's value as Kettle holds it. */
  static Object toKettle( PortableType type, Object value ) {
    if ( value == null ) {
      return null;
    }
    return switch ( type ) {
      case DATE -> Date.from( ( (LocalDate) value ).atStartOfDay( ZoneId.systemDefault() ).toInstant() );
      case TIMESTAMP -> Timestamp.valueOf( (LocalDateTime) value );
      case TIMESTAMP_TZ -> Timestamp.from( ( (OffsetDateTime) value ).toInstant() );
      default -> value;
    };
  }

  /** The connector's column for a Kettle field. */
  static Column column( ValueMetaInterface v ) {
    PortableType t = switch ( v.getType() ) {
      case ValueMetaInterface.TYPE_INTEGER -> PortableType.INTEGER;
      case ValueMetaInterface.TYPE_NUMBER -> PortableType.DOUBLE;
      case ValueMetaInterface.TYPE_BIGNUMBER -> PortableType.DECIMAL;
      case ValueMetaInterface.TYPE_BOOLEAN -> PortableType.BOOLEAN;
      case ValueMetaInterface.TYPE_DATE -> DAY.equals( v.getConversionMask() ) ? PortableType.DATE : PortableType.TIMESTAMP;
      case ValueMetaInterface.TYPE_TIMESTAMP -> PortableType.TIMESTAMP;
      case ValueMetaInterface.TYPE_BINARY -> PortableType.BINARY;
      default -> PortableType.STRING;
    };
    return Column.of( v.getName(), t );
  }

  /** The schema of the rows a step writes. */
  static TableSchema schema( TableRef table, RowMetaInterface row ) {
    List<Column> cols = new ArrayList<>();
    for ( ValueMetaInterface v : row.getValueMetaList() ) {
      cols.add( column( v ) );
    }
    return new TableSchema( table, cols );
  }

  /** A Kettle value as the connector's column type holds it. */
  static Object toPortable( ValueMetaInterface v, Column c, Object value ) throws KettleValueException {
    if ( value == null || v.isNull( value ) ) {
      return null;
    }
    return switch ( c.type() ) {
      case INTEGER -> v.getInteger( value );
      case DOUBLE -> v.getNumber( value );
      case DECIMAL -> {
        BigDecimal b = v.getBigNumber( value );
        yield b;
      }
      case BOOLEAN -> v.getBoolean( value );
      case DATE -> {
        Date d = v.getDate( value );
        yield d == null ? null : LocalDate.ofInstant( d.toInstant(), ZoneId.systemDefault() );
      }
      case TIMESTAMP -> {
        Date d = v.getDate( value );
        yield d == null ? null : d instanceof Timestamp ts ? ts.toLocalDateTime()
          : LocalDateTime.ofInstant( d.toInstant(), ZoneId.systemDefault() );
      }
      case BINARY -> v.getBinary( value );
      case STRING, JSON -> v.getString( value );
      default -> throw new ConnectorException( ConnectorException.Reason.UNSUPPORTED, "the type " + c.type()
        + " of " + c.name() + " can't be written from Kettle" );
    };
  }

  /** {@code a.b.table} or {@code table} as the connector's table. */
  static TableRef table( String namespace, String table ) {
    if ( table == null || table.isBlank() ) {
      throw new ConnectorException( ConnectorException.Reason.CONFIG, "Choose a table" );
    }
    if ( namespace == null || namespace.isBlank() ) {
      return TableRef.of( table.trim() );
    }
    return new TableRef( new org.pentaho.helix.connector.spi.Namespace( List.of( namespace.trim().split( "\\." ) ) ),
      table.trim() );
  }
}
