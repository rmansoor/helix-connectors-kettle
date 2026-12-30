package com.crosswalkdata.helix.connectors.kettle.steps;

import org.pentaho.di.core.row.RowMetaInterface;
import org.pentaho.di.trans.step.BaseStepData;
import org.pentaho.di.trans.step.StepDataInterface;
import org.pentaho.helix.connector.spi.RowStream;
import org.pentaho.helix.connector.spi.TableSchema;
import com.crosswalkdata.helix.connectors.kettle.NativeConnections;

/** What a Connector input or output step holds while it runs. */
public class ConnectorStepData extends BaseStepData implements StepDataInterface {
  NativeConnections.Open open;
  RowStream rows;
  TableSchema schema;
  RowMetaInterface outputRowMeta;
  ConnectorWriter writer;
}
