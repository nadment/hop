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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.Setter;
import org.apache.commons.lang3.StringUtils;
import org.apache.hop.cognos.CognosSoapClient;
import org.apache.hop.cognos.CognosSoapClient.JobRun;
import org.apache.hop.cognos.metadata.CognosConnection;
import org.apache.hop.core.CheckResult;
import org.apache.hop.core.Const;
import org.apache.hop.core.ICheckResult;
import org.apache.hop.core.Result;
import org.apache.hop.core.annotations.Action;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.gui.plugin.GuiElementType;
import org.apache.hop.core.gui.plugin.GuiPlugin;
import org.apache.hop.core.gui.plugin.GuiWidgetElement;
import org.apache.hop.core.gui.plugin.GuiWidgetGroupType;
import org.apache.hop.core.util.StringUtil;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.i18n.BaseMessages;
import org.apache.hop.metadata.api.HopMetadataProperty;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.workflow.WorkflowMeta;
import org.apache.hop.workflow.action.ActionBase;
import org.apache.hop.workflow.action.IAction;

/**
 * Runs a job of IBM Cognos Analytics, a sequence of reports and other steps defined in the Content
 * Store, with the account of a {@link CognosConnection}. The job is run through the SOAP interface
 * of the server (see {@link CognosSoapClient}). The action waits, when asked, for the end of the
 * job, and fails when the job fails.
 */
@Action(
    id = ActionCognosRunJob.ID,
    name = "i18n::ActionCognosRunJob.Name",
    description = "i18n::ActionCognosRunJob.Description",
    categoryDescription = "i18n:org.apache.hop.workflow:ActionCategory.Category.Utility",
    image = "cognos-run-job.svg",
    keywords = "i18n::ActionCognosRunJob.Keywords",
    documentationUrl = "/workflow/actions/cognos-run-job.html")
@GuiPlugin
@Getter
@Setter
public class ActionCognosRunJob extends ActionBase implements IAction {

  private static final Class<?> PKG = ActionCognosRunJob.class;

  /** The plugin id, stored in the workflows. */
  public static final String ID = "COGNOS_RUN_JOB";

  /** How often the history of a running job is read, by default, in seconds. */
  public static final String DEFAULT_POLLING_SECONDS = "10";

  /** The parent of the widgets of the dialog, built from the annotated fields. */
  public static final String GUI_PLUGIN_ELEMENT_PARENT_ID = "ActionCognosRunJob.Dialog.Options";

  /** The id of the widget of the job, next to which the dialog adds its browse button. */
  public static final String WIDGET_ID_JOB = "job";

  /** The id of the table of the parameters, under which the dialog adds a button to get them. */
  public static final String WIDGET_ID_PARAMETERS = "parameters";

  /** The tab of the job and of its wait. */
  private static final String GROUP_GENERAL = "i18n::ActionCognosRunJob.Tab.General";

  /** The tab of the values of the parameters. */
  private static final String GROUP_PARAMETERS = "i18n::ActionCognosRunJob.Tab.Parameters";

  /** The name of the {@link CognosConnection}: the server and the account. */
  @GuiWidgetElement(
      id = "connection",
      order = "0100",
      type = GuiElementType.METADATA,
      metadata = CognosConnection.class,
      label = "i18n::ActionCognosRunJob.Connection.Label",
      toolTip = "i18n::ActionCognosRunJob.Connection.Tooltip",
      parentId = GUI_PLUGIN_ELEMENT_PARENT_ID,
      group = GROUP_GENERAL,
      groupOrder = "1",
      groupType = GuiWidgetGroupType.TABS)
  @HopMetadataProperty(key = "connection")
  private String connection;

  /** The search path, the store ID or the path of the job, may hold variables. */
  @GuiWidgetElement(
      id = WIDGET_ID_JOB,
      order = "0200",
      type = GuiElementType.TEXT,
      label = "i18n::ActionCognosRunJob.Job.Label",
      toolTip = "i18n::ActionCognosRunJob.Job.Tooltip",
      parentId = GUI_PLUGIN_ELEMENT_PARENT_ID,
      group = GROUP_GENERAL,
      groupOrder = "1",
      groupType = GuiWidgetGroupType.TABS)
  @HopMetadataProperty(key = "job")
  private String job;

  /** True to wait for the end of the job, false to go on once it is submitted. */
  @GuiWidgetElement(
      id = "waitForEnd",
      order = "0300",
      type = GuiElementType.CHECKBOX,
      label = "i18n::ActionCognosRunJob.WaitForEnd.Label",
      toolTip = "i18n::ActionCognosRunJob.WaitForEnd.Tooltip",
      parentId = GUI_PLUGIN_ELEMENT_PARENT_ID,
      group = GROUP_GENERAL,
      groupOrder = "1",
      groupType = GuiWidgetGroupType.TABS)
  @HopMetadataProperty(key = "wait_for_end")
  private boolean waitForEnd = true;

  /** How often the history of the running job is read, in seconds, may hold variables. */
  @GuiWidgetElement(
      id = "pollingSeconds",
      order = "0400",
      type = GuiElementType.TEXT,
      label = "i18n::ActionCognosRunJob.PollingSeconds.Label",
      toolTip = "i18n::ActionCognosRunJob.PollingSeconds.Tooltip",
      parentId = GUI_PLUGIN_ELEMENT_PARENT_ID,
      group = GROUP_GENERAL,
      groupOrder = "1",
      groupType = GuiWidgetGroupType.TABS)
  @HopMetadataProperty(key = "polling_seconds")
  private String pollingSeconds = DEFAULT_POLLING_SECONDS;

  /** The values of the parameters of the job, given to its steps. */
  @GuiWidgetElement(
      id = WIDGET_ID_PARAMETERS,
      order = "0500",
      type = GuiElementType.TABLE,
      toolTip = "i18n::ActionCognosRunJob.Parameters.Tooltip",
      parentId = GUI_PLUGIN_ELEMENT_PARENT_ID,
      group = GROUP_PARAMETERS,
      groupOrder = "2",
      groupType = GuiWidgetGroupType.TABS,
      tableRows = 6)
  @HopMetadataProperty(groupKey = "parameters", key = "parameter")
  private List<CognosPrompt> parameters = new ArrayList<>();

  /** Creates the action, waiting for the end of the job. */
  public ActionCognosRunJob() {
    this("");
  }

  /**
   * Creates the action, waiting for the end of the job.
   *
   * @param name the name of the action
   */
  public ActionCognosRunJob(String name) {
    super(name, "");
  }

  /** {@inheritDoc} */
  @Override
  public ActionCognosRunJob clone() {
    ActionCognosRunJob copy = (ActionCognosRunJob) super.clone();
    copy.parameters = new ArrayList<>();
    for (CognosPrompt parameter : parameters) {
      copy.parameters.add(new CognosPrompt(parameter));
    }
    return copy;
  }

  /** {@inheritDoc} The action succeeds or fails, so that success and failure hops are followed. */
  @Override
  public boolean isEvaluation() {
    return true;
  }

  /** {@inheritDoc} A hop drawn from the action is a success hop, skipped when the job fails. */
  @Override
  public boolean isUnconditional() {
    return false;
  }

  /** {@inheritDoc} The connection and the job are needed, the polling interval a number. */
  @Override
  public void check(
      List<ICheckResult> remarks,
      WorkflowMeta workflowMeta,
      IVariables variables,
      IHopMetadataProvider metadataProvider) {
    checkNotBlank(remarks, connection, "NoConnection");
    checkNotBlank(remarks, job, "NoJob");
    String seconds = StringUtils.trimToEmpty(pollingSeconds);
    if (!StringUtil.containsVariableToken(seconds) && pollingMillis(seconds) < 0) {
      addRemark(remarks, "Polling");
    }
  }

  private void checkNotBlank(List<ICheckResult> remarks, String value, String key) {
    if (StringUtils.isBlank(value)) {
      addRemark(remarks, key);
    }
  }

  private void addRemark(List<ICheckResult> remarks, String key) {
    remarks.add(
        new CheckResult(
            ICheckResult.TYPE_RESULT_ERROR,
            BaseMessages.getString(PKG, "ActionCognosRunJob.Check." + key),
            this));
  }

  /**
   * @param seconds a number of seconds, as typed
   * @return the polling interval in milliseconds, -1 when the text isn't a positive number
   */
  static long pollingMillis(String seconds) {
    double value = Const.toDouble(StringUtils.trimToEmpty(seconds), -1);
    return value > 0 ? Math.round(value * 1000) : -1;
  }

  /**
   * {@inheritDoc} Logs on, runs the job, waits when asked for its end and logs off: fails when the
   * job can't be run or fails, or the workflow is stopped meanwhile, the job being then cancelled.
   */
  @Override
  public Result execute(Result result, int nr) {
    result.setResult(false);
    String jobName = resolve(job);
    try {
      String connectionName = resolve(connection);
      if (StringUtils.isAnyBlank(connectionName, jobName)) {
        throw new HopException(BaseMessages.getString(PKG, "ActionCognosRunJob.Error.Missing"));
      }
      String seconds = resolve(pollingSeconds);
      long polling = pollingMillis(seconds);
      if (polling < 0) {
        throw new HopException(
            BaseMessages.getString(PKG, "ActionCognosRunJob.Error.Polling", seconds));
      }
      CognosConnection cognosConnection =
          CognosConnection.load(getMetadataProvider(), connectionName);
      result.setResult(run(cognosConnection, jobName, polling));
    } catch (HopException e) {
      logError(BaseMessages.getString(PKG, "ActionCognosRunJob.Error.Job", jobName), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    if (!result.isResult()) {
      result.increaseErrors(1);
    }
    return result;
  }

  /**
   * Runs the job.
   *
   * @return true when the job succeeded, or was submitted without waiting for its end
   */
  private boolean run(CognosConnection cognosConnection, String jobName, long polling)
      throws HopException, InterruptedException {
    try (CognosSoapClient cognos = cognosConnection.createSoapClient(this, getLogChannel())) {
      cognos.logon();
      logBasic(BaseMessages.getString(PKG, "ActionCognosRunJob.Log.Started", jobName));
      JobRun run =
          cognos.runJob(
              jobName,
              resolveParameters(),
              waitForEnd,
              polling,
              () -> parentWorkflow != null && parentWorkflow.isStopped());
      switch (run.status()) {
        case JobRun.SUBMITTED ->
            logBasic(BaseMessages.getString(PKG, "ActionCognosRunJob.Log.Submitted", jobName));
        case JobRun.STOPPED ->
            logError(BaseMessages.getString(PKG, "ActionCognosRunJob.Error.Stopped", jobName));
        case JobRun.SUCCEEDED ->
            logBasic(BaseMessages.getString(PKG, "ActionCognosRunJob.Log.Ended", jobName));
        default ->
            logError(
                BaseMessages.getString(
                    PKG,
                    "ActionCognosRunJob.Error.Failed",
                    jobName,
                    run.status(),
                    String.join(Const.CR, run.messages())));
      }
      return run.isSuccess();
    }
  }

  /** The parameters with a name, their name and value resolved. */
  List<Map.Entry<String, String>> resolveParameters() {
    return CognosPrompt.resolveAll(parameters, this);
  }
}
