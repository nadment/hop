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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.commons.lang3.StringUtils;
import org.apache.hop.cognos.CognosClient;
import org.apache.hop.cognos.CognosSoapClient;
import org.apache.hop.cognos.CognosSoapClient.ReportEntry;
import org.apache.hop.core.Const;
import org.apache.hop.core.IProgressMonitor;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.logging.LogChannel;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.i18n.BaseMessages;
import org.apache.hop.ui.core.PropsUi;
import org.apache.hop.ui.core.dialog.BaseDialog;
import org.apache.hop.ui.core.dialog.EnterSelectionDialog;
import org.apache.hop.ui.core.gui.GuiCompositeWidgets;
import org.apache.hop.ui.core.widget.ComboVar;
import org.apache.hop.ui.core.widget.TableView;
import org.apache.hop.ui.core.widget.TextVar;
import org.apache.hop.ui.workflow.action.ActionDialog;
import org.apache.hop.workflow.WorkflowMeta;
import org.apache.hop.workflow.action.IAction;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.FormAttachment;
import org.eclipse.swt.layout.FormData;
import org.eclipse.swt.layout.FormLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Listener;
import org.eclipse.swt.widgets.Shell;

/**
 * Edits a {@link ActionCognosRunReport}: the connection, the report, the output format, the file
 * and the values of the prompts. The widgets are built from the annotated fields of the action.
 */
public class ActionCognosRunReportDialog extends ActionDialog {

  private static final Class<?> PKG = ActionCognosRunReport.class;

  private ActionCognosRunReport action;

  private boolean changed;

  private GuiCompositeWidgets widgets;

  /**
   * Creates the dialog, as Hop GUI does for the action.
   *
   * @param parent the parent shell
   * @param action the action to edit
   * @param workflowMeta the workflow of the action
   * @param variables resolves the variables of the fields
   */
  public ActionCognosRunReportDialog(
      Shell parent, IAction action, WorkflowMeta workflowMeta, IVariables variables) {
    super(parent, workflowMeta, variables);
    this.action = (ActionCognosRunReport) action;
  }

  /** {@inheritDoc} */
  @Override
  public IAction open() {
    createShell(BaseMessages.getString(PKG, "ActionCognosRunReport.Name"), action);
    shell.setMinimumSize(650, 500);
    changed = action.hasChanged();
    buildButtonBar().ok(e -> ok()).cancel(e -> cancel()).build();
    addWidgets();
    addBrowseButton();
    addGetParametersButton();
    followFormatWithExtension();
    // The name isn't an annotated widget
    wName.setText(Const.NVL(action.getName(), ""));
    action.setChanged(changed);
    focusActionName();
    BaseDialog.defaultShellHandling(shell, c -> ok(), c -> cancel());
    return action;
  }

  /**
   * Builds the annotated widgets, in tabs, between the separator and the buttons. Each tab scrolls
   * its own fields: the tab folder goes on a plain composite, without the margins that a scrolled
   * composite keeps on its right and bottom for its scroll bars.
   */
  private void addWidgets() {
    Composite wContent = new Composite(shell, SWT.NONE);
    PropsUi.setLook(wContent);
    wContent.setLayout(new FormLayout());
    FormData fdContent = new FormData();
    fdContent.left = new FormAttachment(0, 0);
    fdContent.right = new FormAttachment(100, 0);
    fdContent.top = new FormAttachment(wSpacer, PropsUi.getMargin());
    fdContent.bottom = new FormAttachment(wOk, -2 * PropsUi.getMargin());
    wContent.setLayoutData(fdContent);

    widgets = new GuiCompositeWidgets(variables);
    widgets.createCompositeWidgets(
        action, null, wContent, ActionCognosRunReport.GUI_PLUGIN_ELEMENT_PARENT_ID, null);
    widgets.setWidgetsContents(
        action, wContent, ActionCognosRunReport.GUI_PLUGIN_ELEMENT_PARENT_ID);
  }

  /**
   * Adds a button to the right of the report, to pick it among the reports of the server. The
   * report is an annotated widget: the button shrinks it.
   */
  private void addBrowseButton() {
    Control wReport = widgets.getWidgetsMap().get(ActionCognosRunReport.WIDGET_ID_REPORT);
    if (wReport == null || !(wReport.getLayoutData() instanceof FormData fdReport)) {
      return;
    }
    Button wbReport = new Button(wReport.getParent(), SWT.PUSH);
    PropsUi.setLook(wbReport);
    // As the browse button of a file: same text, same top as the field
    wbReport.setText(BaseMessages.getString("System.Button.Browse"));
    wbReport.setToolTipText(BaseMessages.getString(PKG, "ActionCognosRunReport.Browse.Tooltip"));
    FormData fdbReport = new FormData();
    fdbReport.right = new FormAttachment(100, 0);
    fdbReport.top = fdReport.top;
    wbReport.setLayoutData(fdbReport);
    fdReport.right = new FormAttachment(wbReport, -PropsUi.getMargin());
    wbReport.addListener(SWT.Selection, e -> browseReports(wReport));
    // Hidden with its row, as the browse button of a file
    widgets.getActionWidgetsMap().put(ActionCognosRunReport.WIDGET_ID_REPORT, wbReport);
    wReport.getParent().layout(true, true);
  }

  /**
   * Lists the reports of the server of the connection chosen in the dialog, through a query of the
   * Content Store, then lets the user pick one, searching by its path as the portal shows it, and
   * puts its search path in the report.
   */
  private void browseReports(Control wReport) {
    String title = BaseMessages.getString(PKG, "ActionCognosRunReport.Browse.Title");
    ActionCognosRunReport current = currentAction();
    List<ReportEntry> reports =
        CognosDialogs.call(
            shell,
            metadataProvider,
            variables,
            current.getConnection(),
            title,
            BaseMessages.getString(PKG, "ActionCognosRunReport.Browse.Error"),
            (connection, monitor) -> {
              try (CognosSoapClient cognos =
                  connection.createSoapClient(variables, LogChannel.UI)) {
                cognos.logon();
                monitor.setTaskName(
                    BaseMessages.getString(PKG, "ActionCognosRunReport.Browse.Running"));
                return cognos.listReports();
              }
            });
    if (reports == null) {
      return;
    }
    if (reports.isEmpty()) {
      BaseDialog.openMessageBox(
          shell,
          title,
          BaseMessages.getString(
              PKG, "ActionCognosRunReport.Browse.None", variables.resolve(current.getConnection())),
          SWT.OK | SWT.ICON_INFORMATION);
      return;
    }
    // The search path of each label, a view told as such: the dialog gives back the label picked
    String view = BaseMessages.getString(PKG, "ActionCognosRunReport.Browse.View");
    Map<String, String> searchPaths = new LinkedHashMap<>();
    for (ReportEntry report : reports) {
      searchPaths.putIfAbsent(
          report.isView() ? report.label() + " " + view : report.label(), report.searchPath());
    }
    String label =
        new EnterSelectionDialog(
                shell,
                searchPaths.keySet().toArray(String[]::new),
                title,
                BaseMessages.getString(
                    PKG, "ActionCognosRunReport.Browse.Message", searchPaths.size()))
            .open();
    if (label == null) {
      return;
    }
    String path = searchPaths.get(label);
    // The annotated fields hold variables: a TextVar, a ComboVar
    if (wReport instanceof TextVar textVar) {
      textVar.setText(path);
    }
    offerFormatsOf(current, path);
  }

  /**
   * Offers in the output format the formats the report supports, as Cognos Analytics lists them.
   * The format set is kept, even when the report doesn't support it: the check is the server's.
   *
   * @param current the action as the dialog shows it
   * @param report the search path of the report chosen
   */
  private void offerFormatsOf(ActionCognosRunReport current, String report) {
    Control wFormat = widgets.getWidgetsMap().get(ActionCognosRunReport.WIDGET_ID_FORMAT);
    if (!(wFormat instanceof ComboVar comboVar)) {
      return;
    }
    List<String> formats =
        callCognos(
            current,
            BaseMessages.getString(PKG, "ActionCognosRunReport.Formats.Title"),
            "ActionCognosRunReport.Formats.Error",
            (cognos, monitor) -> cognos.getOutputFormats(report));
    if (formats == null || formats.isEmpty()) {
      return;
    }
    String format = comboVar.getText();
    comboVar.setItems(formats.toArray(String[]::new));
    comboVar.setText(format);
  }

  /**
   * Adds a button centered under the table of the parameters, to fill it with the prompts of the
   * report. The table is an annotated widget: it ends above the button.
   */
  private void addGetParametersButton() {
    if (widgets.getWidgetsMap().get(ActionCognosRunReport.WIDGET_ID_PROMPTS)
        instanceof TableView wPrompts) {
      CognosDialogs.addButtonUnder(
          wPrompts,
          BaseMessages.getString(PKG, "ActionCognosRunReport.GetParameters.Label"),
          BaseMessages.getString(PKG, "ActionCognosRunReport.GetParameters.Tooltip"),
          e -> getParameters(wPrompts));
    }
  }

  /**
   * Reads the prompts of the report chosen in the dialog, then adds to the table those it doesn't
   * have yet, without value: the values already set are kept.
   */
  private void getParameters(TableView wPrompts) {
    String title = BaseMessages.getString(PKG, "ActionCognosRunReport.GetParameters.Title");
    ActionCognosRunReport current = currentAction();
    String report = variables.resolve(current.getReport());
    if (StringUtils.isBlank(report)) {
      BaseDialog.openMessageBox(
          shell,
          title,
          BaseMessages.getString(PKG, "ActionCognosRunReport.GetParameters.NoReport"),
          SWT.OK | SWT.ICON_WARNING);
      return;
    }
    List<String> names =
        callCognos(
            current,
            title,
            "ActionCognosRunReport.GetParameters.Error",
            (cognos, monitor) -> cognos.getPromptNames(report));
    if (names == null) {
      return;
    }
    if (names.isEmpty()) {
      BaseDialog.openMessageBox(
          shell,
          title,
          BaseMessages.getString(PKG, "ActionCognosRunReport.GetParameters.None"),
          SWT.OK | SWT.ICON_INFORMATION);
      return;
    }
    if (CognosDialogs.addNames(wPrompts, names)) {
      action.setChanged();
    }
  }

  /**
   * Gives the file the extension of the output format chosen: a file without extension, or with the
   * extension of another format, follows the format.
   */
  private void followFormatWithExtension() {
    Control wFormat = widgets.getWidgetsMap().get(ActionCognosRunReport.WIDGET_ID_FORMAT);
    Control wFile = widgets.getWidgetsMap().get(ActionCognosRunReport.WIDGET_ID_FILENAME);
    if (!(wFile instanceof TextVar file) || !(wFormat instanceof ComboVar comboVar)) {
      return;
    }
    Listener listener =
        e -> {
          String format = comboVar.getText();
          String filename = file.getText();
          String renamed = ActionCognosRunReport.withExtension(filename, format);
          if (!StringUtils.equals(filename, renamed)) {
            file.setText(renamed);
          }
        };
    comboVar.getCComboWidget().addListener(SWT.Modify, listener);
  }

  /** The action as the dialog shows it. */
  private ActionCognosRunReport currentAction() {
    ActionCognosRunReport current = new ActionCognosRunReport();
    widgets.getWidgetsContents(current, ActionCognosRunReport.GUI_PLUGIN_ELEMENT_PARENT_ID);
    return current;
  }

  /** A call to Cognos Analytics, made once logged on. */
  @FunctionalInterface
  private interface CognosCall<T> {

    /**
     * @param cognos the client, logged on
     * @param monitor the monitor of the progress dialog
     * @return the result of the call
     * @throws HopException if the call fails
     */
    T call(CognosClient cognos, IProgressMonitor monitor) throws HopException;
  }

  /**
   * Logs on to the server of the connection chosen in the dialog and makes a call, behind a
   * progress dialog, then logs off. A missing connection or an error is told to the user.
   *
   * @param current the action as the dialog shows it
   * @param title the title of the dialogs
   * @param errorKey the key of the message of an error
   * @param call the call
   * @return its result, null when it isn't made or fails
   */
  private <T> T callCognos(
      ActionCognosRunReport current, String title, String errorKey, CognosCall<T> call) {
    return CognosDialogs.call(
        shell,
        metadataProvider,
        variables,
        current.getConnection(),
        title,
        BaseMessages.getString(PKG, errorKey),
        (connection, monitor) -> {
          try (CognosClient cognos = connection.createClient(variables, LogChannel.UI)) {
            cognos.logon();
            return call.call(cognos, monitor);
          }
        });
  }

  /** {@inheritDoc} */
  @Override
  protected void onActionNameModified() {
    action.setChanged();
  }

  private void cancel() {
    action.setChanged(changed);
    action = null;
    dispose();
  }

  private void ok() {
    action.setName(wName.getText());
    widgets.getWidgetsContents(action, ActionCognosRunReport.GUI_PLUGIN_ELEMENT_PARENT_ID);
    action.setChanged();
    dispose();
  }
}
