package com.crosswalkdata.helix.connectors.kettle.ui;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.BusyIndicator;
import org.eclipse.swt.custom.CCombo;
import org.eclipse.swt.layout.FormAttachment;
import org.eclipse.swt.layout.FormData;
import org.eclipse.swt.layout.FormLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.MessageBox;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;
import org.pentaho.di.core.Const;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.BaseStepMeta;
import org.pentaho.di.trans.step.StepDialogInterface;
import org.pentaho.di.ui.core.dialog.EnterSelectionDialog;
import org.pentaho.di.ui.core.dialog.ErrorDialog;
import org.pentaho.di.ui.trans.step.BaseStepDialog;
import com.crosswalkdata.helix.connectors.kettle.ConnectorCatalog;

/**
 * What the two connector step dialogs share (CWBA-757): the step name, the connection picked from the connections the
 * Helix server shares with the signed-in user, and the table picked from the connection's browse.
 *
 * <p>Only names go into the step: the connection's name, the table's namespace and name, columns. The dialog never
 * asks for, shows or keeps a setting or a secret of the connection (the server's catalog doesn't return them).
 * Without a Helix repository the fields still take names and variables by hand.
 */
abstract class ConnectorStepDialog extends BaseStepDialog implements StepDialogInterface {

  protected final Optional<ConnectorCatalog> catalog;
  protected List<ConnectorCatalog.Shared> shared = List.of();
  protected List<ConnectorCatalog.Table> tables = List.of();

  protected CCombo wConnection;
  protected CCombo wTable;
  protected Text wNamespace;
  protected int middle;
  protected int margin;

  ConnectorStepDialog( Shell parent, Object in, TransMeta transMeta, String stepname ) {
    this( parent, in, transMeta, stepname, ConnectorCatalog::ofDesigner );
  }

  ConnectorStepDialog( Shell parent, Object in, TransMeta transMeta, String stepname,
                       Supplier<Optional<ConnectorCatalog>> catalog ) {
    super( parent, (BaseStepMeta) in, transMeta, stepname );
    this.catalog = catalog.get();
  }

  /** The dialog's window, while it is open. */
  Shell window() {
    return shell;
  }

  /** Whether the step writes: the connections listed are the ones shared for writing. */
  protected abstract boolean writes();

  protected Shell openShell( String title ) {
    shell = new Shell( getParent(), SWT.DIALOG_TRIM | SWT.RESIZE | SWT.MIN | SWT.MAX );
    props.setLook( shell );
    setShellImage( shell, baseStepMeta );
    changed = baseStepMeta.hasChanged();
    FormLayout layout = new FormLayout();
    layout.marginWidth = Const.FORM_MARGIN;
    layout.marginHeight = Const.FORM_MARGIN;
    shell.setLayout( layout );
    shell.setText( title );
    middle = props.getMiddlePct();
    margin = Const.MARGIN;
    return shell;
  }

  protected Control stepNameLine() {
    wlStepname = label( "Step name", null );
    wStepname = new Text( shell, SWT.SINGLE | SWT.LEFT | SWT.BORDER );
    wStepname.setText( stepname );
    props.setLook( wStepname );
    wStepname.addModifyListener( e -> baseStepMeta.setChanged() );
    place( wlStepname, wStepname, null, null );
    return wStepname;
  }

  /** The connection line, and the server's note when the designer isn't signed in to a Helix repository. */
  protected Control connectionLine( Control above ) {
    Label wl = label( "Connector connection", above );
    Button wRefresh = button( "Refresh", e -> loadConnections( true ) );
    wConnection = new CCombo( shell, SWT.BORDER );
    props.setLook( wConnection );
    wConnection.setToolTipText( catalog.isPresent()
      ? "The connector connections the Helix server shares with you for " + ( writes() ? "writing" : "reading" )
      : "Sign in to a Helix repository to pick from the server's connections; until then type the name" );
    wConnection.addModifyListener( e -> {
      baseStepMeta.setChanged();
      connectionChanged();
    } );
    place( wl, wConnection, wRefresh, above );
    return wConnection;
  }

  protected Control tableLine( Control above ) {
    Label wl = label( "Table", above );
    Button wBrowse = button( "Browse...", e -> browseTables() );
    wTable = new CCombo( shell, SWT.BORDER );
    props.setLook( wTable );
    wTable.addModifyListener( e -> baseStepMeta.setChanged() );
    wTable.addListener( SWT.Selection, e -> pickTable( wTable.getSelectionIndex() ) );
    place( wl, wTable, wBrowse, above );
    Label wlNs = label( "Namespace (schema)", wTable );
    wNamespace = new Text( shell, SWT.SINGLE | SWT.LEFT | SWT.BORDER );
    props.setLook( wNamespace );
    wNamespace.addModifyListener( e -> baseStepMeta.setChanged() );
    place( wlNs, wNamespace, null, wTable );
    return wNamespace;
  }

  /** Called when the connection's text changes. */
  protected void connectionChanged() {
  }

  /** The connector's id of the chosen connection, if the server listed it. */
  protected Optional<String> connectorOfChoice() {
    String name = wConnection.getText();
    return shared.stream().filter( s -> s.name().equals( name ) ).map( ConnectorCatalog.Shared::connector ).findFirst();
  }

  protected void loadConnections( boolean tell ) {
    if ( catalog.isEmpty() ) {
      if ( tell ) {
        info( "Not signed in to a Helix repository",
          "Connect the designer to a Helix server's repository to pick a connection it shares with you." );
      }
      return;
    }
    String keep = wConnection.getText();
    run( "The connections can't be listed", () -> {
      shared = catalog.get().connections( writes() );
      wConnection.setItems( shared.stream().map( ConnectorCatalog.Shared::name ).toArray( String[]::new ) );
      wConnection.setText( keep );
      if ( tell && shared.isEmpty() ) {
        info( "No connections", "The server shares no connector connection with you for "
          + ( writes() ? "writing." : "reading." ) );
      }
    } );
  }

  protected void browseTables() {
    String name = transMeta.environmentSubstitute( wConnection.getText() );
    if ( catalog.isEmpty() || name == null || name.isBlank() ) {
      info( "Choose a connection", catalog.isEmpty()
        ? "Connect the designer to a Helix server's repository to browse a connection's tables."
        : "Choose the connection first." );
      return;
    }
    run( "The tables of " + name + " can't be listed", () -> {
      tables = catalog.get().tables( name );
      String keep = wTable.getText();
      wTable.setItems( tables.stream().map( Object::toString ).toArray( String[]::new ) );
      wTable.setText( keep );
      wTable.setListVisible( !tables.isEmpty() );
    } );
  }

  private void pickTable( int i ) {
    if ( i >= 0 && i < tables.size() ) {
      ConnectorCatalog.Table t = tables.get( i );
      wTable.setText( t.name() );
      wNamespace.setText( t.namespaceText() );
    }
  }

  /** The table as the fields name it now. */
  protected ConnectorCatalog.Table currentTable() {
    String ns = transMeta.environmentSubstitute( wNamespace.getText() );
    List<String> parts = ns == null || ns.isBlank() ? List.of() : Arrays.asList( ns.split( "\\." ) );
    return new ConnectorCatalog.Table( parts, transMeta.environmentSubstitute( wTable.getText() ) );
  }

  /** Lets the user pick some of the table's columns; the picked ones, or empty when cancelled. */
  protected Optional<List<String>> pickColumns( String title, List<String> chosen ) {
    String name = transMeta.environmentSubstitute( wConnection.getText() );
    if ( catalog.isEmpty() || name == null || name.isBlank() || wTable.getText().isBlank() ) {
      info( "Choose a table", "Choose the connection and the table first." );
      return Optional.empty();
    }
    List<ConnectorCatalog.Column> cols = new ArrayList<>();
    run( "The columns can't be read", () -> cols.addAll( catalog.get().columns( name, currentTable() ) ) );
    if ( cols.isEmpty() ) {
      return Optional.empty();
    }
    String[] names = cols.stream().map( ConnectorCatalog.Column::name ).toArray( String[]::new );
    EnterSelectionDialog d = new EnterSelectionDialog( shell, names, title, "Choose the columns" );
    d.setMulti( true );
    List<Integer> pre = new ArrayList<>();
    for ( int i = 0; i < names.length; i++ ) {
      if ( chosen.contains( names[ i ] ) ) {
        pre.add( i );
      }
    }
    d.setSelectedNrs( pre.stream().mapToInt( Integer::intValue ).toArray() );
    if ( d.open() == null ) {
      return Optional.empty();
    }
    List<String> out = new ArrayList<>();
    for ( int i : d.getSelectionIndeces() ) {
      out.add( names[ i ] );
    }
    return Optional.of( out );
  }

  protected static List<String> split( String s ) {
    List<String> out = new ArrayList<>();
    if ( s != null ) {
      for ( String p : s.split( "," ) ) {
        if ( !p.isBlank() ) {
          out.add( p.trim() );
        }
      }
    }
    return out;
  }

  protected void run( String failure, Runnable r ) {
    BusyIndicator.showWhile( shell.getDisplay(), () -> {
      try {
        r.run();
      } catch ( RuntimeException e ) {
        new ErrorDialog( shell, "Helix connectors", failure + ": " + e.getMessage(), e );
      }
    } );
  }

  protected void info( String title, String message ) {
    MessageBox box = new MessageBox( shell, SWT.OK | SWT.ICON_INFORMATION );
    box.setText( title );
    box.setMessage( message );
    box.open();
  }

  protected Label label( String text, Control above ) {
    Label l = new Label( shell, SWT.RIGHT );
    l.setText( text );
    props.setLook( l );
    return l;
  }

  protected Button button( String text, org.eclipse.swt.widgets.Listener onClick ) {
    Button b = new Button( shell, SWT.PUSH );
    b.setText( text );
    props.setLook( b );
    b.addListener( SWT.Selection, onClick );
    return b;
  }

  /** A line: the label left of the middle, the field to its right, an optional button at the end. */
  protected void place( Control label, Control field, Control button, Control above ) {
    FormData fl = new FormData();
    fl.left = new FormAttachment( 0, 0 );
    fl.right = new FormAttachment( middle, -margin );
    fl.top = above == null ? new FormAttachment( 0, margin ) : new FormAttachment( above, margin * 2 );
    label.setLayoutData( fl );
    if ( button != null ) {
      FormData fb = new FormData();
      fb.right = new FormAttachment( 100, 0 );
      fb.top = above == null ? new FormAttachment( 0, margin ) : new FormAttachment( above, margin );
      button.setLayoutData( fb );
    }
    FormData ff = new FormData();
    ff.left = new FormAttachment( middle, 0 );
    ff.right = button == null ? new FormAttachment( 100, 0 ) : new FormAttachment( button, -margin );
    ff.top = above == null ? new FormAttachment( 0, margin ) : new FormAttachment( above, margin * 2 );
    field.setLayoutData( ff );
  }

  /** OK and Cancel (and the step's own buttons) under {@code last}; Enter in a text field is OK. */
  protected void buttons( Control last, Button... extra ) {
    wOK = new Button( shell, SWT.PUSH );
    wOK.setText( "OK" );
    wCancel = new Button( shell, SWT.PUSH );
    wCancel.setText( "Cancel" );
    List<Button> all = new ArrayList<>( List.of( wOK ) );
    all.addAll( List.of( extra ) );
    all.add( wCancel );
    setButtonPositions( all.toArray( new Button[ 0 ] ), margin, last );
    wOK.addListener( SWT.Selection, e -> ok() );
    wCancel.addListener( SWT.Selection, e -> cancel() );
    shell.addListener( SWT.Close, e -> {
      e.doit = false;
      cancel();
    } );
  }

  protected String loop() {
    setSize();
    shell.open();
    loadConnections( false );
    while ( !shell.isDisposed() ) {
      if ( !shell.getDisplay().readAndDispatch() ) {
        shell.getDisplay().sleep();
      }
    }
    return stepname;
  }

  protected abstract void save();

  protected void ok() {
    if ( Const.isEmpty( wStepname.getText() ) ) {
      return;
    }
    stepname = wStepname.getText();
    save();
    dispose();
  }

  protected void cancel() {
    stepname = null;
    ( (org.pentaho.di.trans.step.BaseStepMeta) baseStepMeta ).setChanged( changed );
    dispose();
  }
}
