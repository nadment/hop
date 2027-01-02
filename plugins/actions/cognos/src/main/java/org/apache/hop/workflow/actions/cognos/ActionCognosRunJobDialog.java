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
import org.apache.hop.cognos.CognosSoapClient;
import org.apache.hop.cognos.CognosSoapClient.JobEntry;
import org.apache.hop.core.Const;
import org.apache.hop.core.logging.LogChannel;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.i18n.BaseMessages;
import org.apache.hop.ui.core.PropsUi;
import org.apache.hop.ui.core.dialog.BaseDialog;
import org.apache.hop.ui.core.dialog.EnterSelectionDialog;
import org.apache.hop.ui.core.gui.GuiCompositeWidgets;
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
import org.eclipse.swt.widgets.Shell;

/**
 * Edits a {@link ActionCognosRunJob}: the connection, the job, its wait and the values of its
 * parameters. The widgets are built from the annotated fields of the action.
 */
public class ActionCognosRunJobDialog extends ActionDialog {

  private static final Class<?> PKG = ActionCognosRunJob.class;

  private ActionCognosRunJob action;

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
  public ActionCognosRunJobDialog(
      Shell parent, IAction action, WorkflowMeta workflowMeta, IVariables variables) {
    super(parent, workflowMeta, variables);
    this.action = (ActionCognosRunJob) action;
  }

  /** {@inheritDoc} */
  @Override
  public IAction open() {
    createShell(BaseMessages.getString(PKG, "ActionCognosRunJob.Name"), action);
    shell.setMinimumSize(650, 450);
    changed = action.hasChanged();
    buildButtonBar().ok(e -> ok()).cancel(e -> cancel()).build();
    addWidgets();
    addBrowseButton();
    if (widgets.getWidgetsMap().get(ActionCognosRunJob.WIDGET_ID_PARAMETERS)
        instanceof TableView wParameters) {
      CognosDialogs.addButtonUnder(
          wParameters,
          BaseMessages.getString(PKG, "ActionCognosRunJob.GetParameters.Label"),
          BaseMessages.getString(PKG, "ActionCognosRunJob.GetParameters.Tooltip"),
          e -> getParameters(wParameters));
    }
    // The name isn't an annotated widget
    wName.setText(Const.NVL(action.getName(), ""));
    action.setChanged(changed);
    focusActionName();
    BaseDialog.defaultShellHandling(shell, c -> ok(), c -> cancel());
    return action;
  }

  /**
   * Builds the annotated widgets, in tabs, between the separator and the buttons, on a plain
   * composite as the dialog of the report does.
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
        action, null, wContent, ActionCognosRunJob.GUI_PLUGIN_ELEMENT_PARENT_ID, null);
    widgets.setWidgetsContents(action, wContent, ActionCognosRunJob.GUI_PLUGIN_ELEMENT_PARENT_ID);
  }

  /** Adds a button to the right of the job, to pick it among the jobs of the server. */
  private void addBrowseButton() {
    Control wJob = widgets.getWidgetsMap().get(ActionCognosRunJob.WIDGET_ID_JOB);
    if (wJob == null || !(wJob.getLayoutData() instanceof FormData fdJob)) {
      return;
    }
    Button wbJob = new Button(wJob.getParent(), SWT.PUSH);
    PropsUi.setLook(wbJob);
    wbJob.setText(BaseMessages.getString("System.Button.Browse"));
    wbJob.setToolTipText(BaseMessages.getString(PKG, "ActionCognosRunJob.Browse.Tooltip"));
    FormData fdbJob = new FormData();
    fdbJob.right = new FormAttachment(100, 0);
    fdbJob.top = fdJob.top;
    wbJob.setLayoutData(fdbJob);
    fdJob.right = new FormAttachment(wbJob, -PropsUi.getMargin());
    wbJob.addListener(SWT.Selection, e -> browseJobs(wJob));
    widgets.getActionWidgetsMap().put(ActionCognosRunJob.WIDGET_ID_JOB, wbJob);
    wJob.getParent().layout(true, true);
  }

  /**
   * Lists the jobs of the server of the connection chosen in the dialog, then lets the user pick
   * one, searching by its path as the portal shows it, and puts its search path in the job.
   */
  private void browseJobs(Control wJob) {
    String title = BaseMessages.getString(PKG, "ActionCognosRunJob.Browse.Title");
    ActionCognosRunJob current = currentAction();
    List<JobEntry> jobs =
        CognosDialogs.call(
            shell,
            metadataProvider,
            variables,
            current.getConnection(),
            title,
            BaseMessages.getString(PKG, "ActionCognosRunJob.Browse.Error"),
            (connection, monitor) -> {
              try (CognosSoapClient cognos =
                  connection.createSoapClient(variables, LogChannel.UI)) {
                cognos.logon();
                monitor.setTaskName(
                    BaseMessages.getString(PKG, "ActionCognosRunJob.Browse.Running"));
                return cognos.listJobs();
              }
            });
    if (jobs == null) {
      return;
    }
    if (jobs.isEmpty()) {
      BaseDialog.openMessageBox(
          shell,
          title,
          BaseMessages.getString(
              PKG, "ActionCognosRunJob.Browse.None", variables.resolve(current.getConnection())),
          SWT.OK | SWT.ICON_INFORMATION);
      return;
    }
    // The search path of each label: the dialog gives back the label picked
    Map<String, String> searchPaths = new LinkedHashMap<>();
    for (JobEntry job : jobs) {
      searchPaths.putIfAbsent(job.label(), job.searchPath());
    }
    String label =
        new EnterSelectionDialog(
                shell,
                searchPaths.keySet().toArray(String[]::new),
                title,
                BaseMessages.getString(
                    PKG, "ActionCognosRunJob.Browse.Message", searchPaths.size()))
            .open();
    if (label == null) {
      return;
    }
    String path = searchPaths.get(label);
    // The annotated fields hold variables: a TextVar
    if (wJob instanceof TextVar textVar) {
      textVar.setText(path);
    }
  }

  /**
   * Reads the prompts of the reports run by the steps of the job chosen in the dialog, then adds to
   * the table those it doesn't have yet, without value: the values already set are kept.
   */
  private void getParameters(TableView wParameters) {
    String title = BaseMessages.getString(PKG, "ActionCognosRunJob.GetParameters.Title");
    ActionCognosRunJob current = currentAction();
    String job = variables.resolve(current.getJob());
    if (StringUtils.isBlank(job)) {
      BaseDialog.openMessageBox(
          shell,
          title,
          BaseMessages.getString(PKG, "ActionCognosRunJob.GetParameters.NoJob"),
          SWT.OK | SWT.ICON_WARNING);
      return;
    }
    List<String> names =
        CognosDialogs.call(
            shell,
            metadataProvider,
            variables,
            current.getConnection(),
            title,
            BaseMessages.getString(PKG, "ActionCognosRunJob.GetParameters.Error"),
            (connection, monitor) -> {
              monitor.setTaskName(
                  BaseMessages.getString(PKG, "ActionCognosRunJob.GetParameters.Steps"));
              return connection.getJobPromptNames(
                  variables,
                  LogChannel.UI,
                  job,
                  (report, read, total) -> {
                    // The bar tells the reports read, the line the one being read
                    if (read == 0) {
                      monitor.beginTask(
                          BaseMessages.getString(
                              PKG, "ActionCognosRunJob.GetParameters.Reports", total),
                          total);
                    } else {
                      monitor.worked(1);
                    }
                    monitor.subTask(report);
                  });
            });
    if (names == null) {
      return;
    }
    if (names.isEmpty()) {
      BaseDialog.openMessageBox(
          shell,
          title,
          BaseMessages.getString(PKG, "ActionCognosRunJob.GetParameters.None"),
          SWT.OK | SWT.ICON_INFORMATION);
      return;
    }
    if (CognosDialogs.addNames(wParameters, names)) {
      action.setChanged();
    }
  }

  /** The action as the dialog shows it. */
  private ActionCognosRunJob currentAction() {
    ActionCognosRunJob current = new ActionCognosRunJob();
    widgets.getWidgetsContents(current, ActionCognosRunJob.GUI_PLUGIN_ELEMENT_PARENT_ID);
    return current;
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
    widgets.getWidgetsContents(action, ActionCognosRunJob.GUI_PLUGIN_ELEMENT_PARENT_ID);
    action.setChanged();
    dispose();
  }
}
