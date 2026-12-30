package com.crosswalkdata.helix.connectors.kettle;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.pentaho.di.core.extension.ExtensionPoint;
import org.pentaho.di.core.extension.ExtensionPointInterface;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.variables.VariableSpace;
import org.pentaho.di.job.Job;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.step.StepInitThread;
import org.pentaho.helix.grants.RunGrantClient;

/**
 * Runs on Tray and Carte workers (CWBA-624d): the run's grant, from the run's own variables, for the plugins that call
 * the Helix server for that run. The server sends a run with {@code HELIX_RUN_GRANT} (the grant, used once),
 * {@code HELIX_RUN_ID} and {@code HELIX_SERVER_URL}. When a step is about to start (or a job starts), this keeps one
 * {@link RunGrantClient} per run id; the client binds the grant on its first call. When the run's top-level
 * transformation or job finishes, the client is dropped.
 *
 * <p>Plugins get the client of the run a step belongs to with {@link #client(VariableSpace)}, from that step's
 * variables, never from a global. Connector connections use it through {@link GrantConnections}. Nothing here logs
 * the grant; the run's log names the run id only.
 */
public final class WorkerGrants {

  public static final String VAR_GRANT = "HELIX_RUN_GRANT";
  public static final String VAR_RUN = ReferenceUrls.RUN_VARIABLE;
  public static final String VAR_SERVER = "HELIX_SERVER_URL";
  /** A run is forgotten this long after it was first seen, if its end was never seen. */
  static final long FORGET_AFTER_MS = 25L * 60 * 60 * 1000;

  private record Held( RunGrantClient client, long since ) {
  }

  private static final Map<String, Held> RUNS = new ConcurrentHashMap<>();

  private WorkerGrants() {
  }

  /** The grant client of the run whose variables these are; empty when the run has no grant. */
  public static Optional<RunGrantClient> client( VariableSpace variables ) {
    if ( variables == null ) {
      return Optional.empty();
    }
    String run = variables.getVariable( VAR_RUN );
    if ( run == null || run.isBlank() ) {
      return Optional.empty();
    }
    Held held = RUNS.get( run );
    if ( held == null ) {
      register( variables );
      held = RUNS.get( run );
    }
    return held == null ? Optional.empty() : Optional.of( held.client() );
  }

  /** The grant client of a run, by its id (the id comes from a connection's reference URL). */
  public static Optional<RunGrantClient> client( String runId ) {
    Held h = runId == null ? null : RUNS.get( runId );
    return h == null ? Optional.empty() : Optional.of( h.client() );
  }

  /** Keeps a client for the run these variables belong to, if they carry a grant. */
  static void register( VariableSpace variables ) {
    String run = variables.getVariable( VAR_RUN );
    String grant = variables.getVariable( VAR_GRANT );
    String server = variables.getVariable( VAR_SERVER );
    if ( run == null || run.isBlank() || grant == null || grant.isBlank() || grant.startsWith( "${" )
      || server == null || server.isBlank() ) {
      return;
    }
    forgetOld();
    RUNS.computeIfAbsent( run, r -> new Held( new RunGrantClient( server, grant ), System.currentTimeMillis() ) );
  }

  static void finished( String runId ) {
    if ( runId != null ) {
      RUNS.remove( runId );
    }
  }

  private static void forgetOld() {
    long now = System.currentTimeMillis();
    RUNS.values().removeIf( h -> now - h.since() > FORGET_AFTER_MS );
  }

  /** Runs held, for tests. */
  static int size() {
    return RUNS.size();
  }

  /** Before each step starts: the step's variables are the run's. */
  @ExtensionPoint( id = "HelixRunGrantStep", extensionPointId = "StepBeforeInitialize",
    description = "Helix: the run grant of a run on a worker" )
  public static class OnStep implements ExtensionPointInterface {
    @Override
    public void callExtensionPoint( LogChannelInterface log, Object object ) {
      if ( object instanceof StepInitThread t && t.getCombi() != null && t.getCombi().step != null ) {
        register( t.getCombi().step );
      }
    }
  }

  /** When a job starts: its entries (SQL, table checks) use connections without steps. */
  @ExtensionPoint( id = "HelixRunGrantJobStart", extensionPointId = "JobStart",
    description = "Helix: the run grant of a run on a worker" )
  public static class OnJobStart implements ExtensionPointInterface {
    @Override
    public void callExtensionPoint( LogChannelInterface log, Object object ) {
      if ( object instanceof Job job ) {
        register( job );
      }
    }
  }

  /** When the run's top-level transformation finishes. */
  @ExtensionPoint( id = "HelixRunGrantTransFinish", extensionPointId = "TransformationFinish",
    description = "Helix: drops the run grant when the run ends" )
  public static class OnTransFinish implements ExtensionPointInterface {
    @Override
    public void callExtensionPoint( LogChannelInterface log, Object object ) {
      if ( object instanceof Trans trans && trans.getParentJob() == null && trans.getParentTrans() == null ) {
        finished( trans.getVariable( VAR_RUN ) );
      }
    }
  }

  /** When the run's top-level job finishes. */
  @ExtensionPoint( id = "HelixRunGrantJobFinish", extensionPointId = "JobFinish",
    description = "Helix: drops the run grant when the run ends" )
  public static class OnJobFinish implements ExtensionPointInterface {
    @Override
    public void callExtensionPoint( LogChannelInterface log, Object object ) {
      if ( object instanceof Job job && job.getParentJob() == null && job.getParentTrans() == null ) {
        finished( job.getVariable( VAR_RUN ) );
      }
    }
  }
}
