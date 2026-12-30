package com.crosswalkdata.helix.connectors.kettle;

/**
 * A Kettle database type made for one connector (CWBA-624). Each instance knows its connector, so Kettle can find the
 * plugin, and with it the connector's class loader, from the instance alone ({@link ConnectorRegistryExtension}).
 */
public interface ConnectorType {

  /** The connector this type is for; set once, when the plugin makes the instance. */
  ConnectorBinding connectorBinding();

  void bind( ConnectorBinding binding );

  /**
   * The Kettle type id of this instance, or null before it is bound. {@link ConnectorRegistryExtension} calls it by
   * name, because Kettle may load the extension in another class loader than the types.
   */
  default String connectorTypeId() {
    ConnectorBinding b = connectorBinding();
    return b == null ? null : b.typeId();
  }
}
