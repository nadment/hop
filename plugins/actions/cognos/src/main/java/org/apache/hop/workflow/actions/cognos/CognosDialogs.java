/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hop.workflow.actions.cognos;

import java.lang.reflect.InvocationTargetException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.lang3.StringUtils;
import org.apache.hop.cognos.metadata.CognosConnection;
import org.apache.hop.core.IProgressMonitor;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.i18n.BaseMessages;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.pipeline.transform.BaseTransformMeta;
import org.apache.hop.ui.core.PropsUi;
import org.apache.hop.ui.core.dialog.BaseDialog;
import org.apache.hop.ui.core.dialog.DialogBoxWithButtons;
import org.apache.hop.ui.core.dialog.ErrorDialog;
import org.apache.hop.ui.core.dialog.ProgressMonitorDialog;
import org.apache.hop.ui.core.gui.GuiCompositeWidgets;
import org.apache.hop.ui.core.widget.TableView;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.FormAttachment;
import org.eclipse.swt.layout.FormData;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Listener;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.TableItem;

/** What the dialogs of the Cognos Analytics actions share: calling the server from the dialog. */
final class CognosDialogs {

  private static final Class<?> PKG = ActionCognosRunReport.class;

  /** The messages of the dialogs of the transforms, for the buttons of the same question. */
  private static final Class<?> TRANSFORM_PKG = BaseTransformMeta.class;

  private CognosDialogs() {}

  /** A call to Cognos Analytics, made behind a progress dialog. */
  @FunctionalInterface
  interface Call<T> {

    /**
     * @param connection the connection chosen in the dialog
     * @param monitor the monitor of the progress dialog
     * @return the result of the call
     * @throws HopException if the call fails
     */
    T call(CognosConnection connection, IProgressMonitor monitor) throws HopException;
  }

  /**
   * Makes a call with a connection chosen in a dialog, behind a progress dialog. A missing
   * connection or an error is told to the user.
   *
   * @param shell the shell of the dialog
   * @param metadataProvider loads the connection
   * @param variables resolves the name of the connection
   * @param connectionName the name of the connection, as the dialog shows it
   * @param title the title of the dialogs
   * @param errorMessage the message of an error
   * @param call the call, logging on and off itself
   * @return its result, null when it isn't made or fails
   */
  static <T> T call(
      Shell shell,
      IHopMetadataProvider metadataProvider,
      IVariables variables,
      String connectionName,
      String title,
      String errorMessage,
      Call<T> call) {
    String name = variables.resolve(connectionName);
    if (StringUtils.isBlank(name)) {
      BaseDialog.openMessageBox(
          shell,
          title,
          BaseMessages.getString(PKG, "ActionCognosRunReport.Browse.NoConnection"),
          SWT.OK | SWT.ICON_WARNING);
      return null;
    }
    AtomicReference<T> result = new AtomicReference<>();
    try {
      CognosConnection connection = CognosConnection.load(metadataProvider, name);
      new ProgressMonitorDialog(shell)
          .run(
              false,
              monitor -> {
                monitor.beginTask(
                    BaseMessages.getString(PKG, "ActionCognosRunReport.Browse.Logon"), 1);
                try {
                  result.set(call.call(connection, monitor));
                } catch (HopException | RuntimeException | Error e) {
                  // The progress dialog passes on an InvocationTargetException only: any other
                  // error would end its worker silently. No monitor.done() here: it would close
                  // the dialog before the error is passed on, and run() would return normally.
                  // The dialog closes itself once the work has ended.
                  throw new InvocationTargetException(e);
                }
              });
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    } catch (Exception e) {
      Throwable error =
          e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
      new ErrorDialog(shell, title, errorMessage, error);
      return null;
    }
    return result.get();
  }

  /**
   * Adds a button centered under a table, as the buttons under the table of a dialog. The table is
   * an annotated widget: it ends above the button.
   *
   * @param table the table
   * @param label the label of the button
   * @param toolTip its tool tip
   * @param listener called when the button is pressed
   */
  static void addButtonUnder(TableView table, String label, String toolTip, Listener listener) {
    if (!(table.getLayoutData() instanceof FormData fdTable)) {
      return;
    }
    Composite parent = table.getParent();
    Button button = new Button(parent, SWT.PUSH);
    PropsUi.setLook(button);
    button.setText(label);
    button.setToolTipText(toolTip);
    FormData fdButton = new FormData();
    fdButton.left = new FormAttachment(50, -button.computeSize(SWT.DEFAULT, SWT.DEFAULT).x / 2);
    fdButton.bottom = new FormAttachment(100, 0);
    button.setLayoutData(fdButton);
    fdTable.bottom = new FormAttachment(button, -PropsUi.getMargin());
    button.addListener(SWT.Selection, listener);
    GuiCompositeWidgets.updateScrolledMinSize(parent);
  }

  /**
   * Adds names to a table of names and values, without value. When the table already has names, the
   * user chooses, as for the fields of a transform, between adding the names it doesn't have yet,
   * the values already set being kept, and clearing it before adding them all.
   *
   * @param table the table, the name in its first column
   * @param names the names to add
   * @return true when the table is changed
   */
  static boolean addNames(TableView table, List<String> names) {
    Set<String> known = new HashSet<>();
    for (TableItem item : table.getTable().getItems()) {
      if (StringUtils.isNotBlank(item.getText(1))) {
        known.add(item.getText(1));
      }
    }
    if (!known.isEmpty()) {
      // The buttons of the question of the fields of a transform: 0 add new, 1 clear and add all
      int choice =
          new DialogBoxWithButtons(
                      table.getShell(),
                      BaseMessages.getString(
                          PKG, "ActionCognosRunReport.GetParameters.Choice.Title"),
                      BaseMessages.getString(
                          PKG,
                          "ActionCognosRunReport.GetParameters.Choice.Message",
                          known.size(),
                          names.size()),
                      new String[] {
                        BaseMessages.getString(TRANSFORM_PKG, "BaseTransformDialog.AddNew"),
                        BaseMessages.getString(TRANSFORM_PKG, "BaseTransformDialog.ClearAndAdd"),
                        BaseMessages.getString(TRANSFORM_PKG, "BaseTransformDialog.Cancel"),
                      })
                  .open()
              & 0xFF;
      if (choice == 1) {
        table.clearAll(false);
        known.clear();
      } else if (choice != 0) {
        return false;
      }
    }
    boolean isAdded = false;
    for (String name : names) {
      if (known.add(name)) {
        new TableItem(table.getTable(), SWT.NONE).setText(1, name);
        isAdded = true;
      }
    }
    table.removeEmptyRows();
    table.setRowNums();
    table.optWidth(true);
    return isAdded;
  }
}
