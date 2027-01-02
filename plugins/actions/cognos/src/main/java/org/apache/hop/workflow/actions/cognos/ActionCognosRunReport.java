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

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.Setter;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.vfs2.FileObject;
import org.apache.hop.cognos.CognosClient;
import org.apache.hop.cognos.metadata.CognosConnection;
import org.apache.hop.core.CheckResult;
import org.apache.hop.core.ICheckResult;
import org.apache.hop.core.Result;
import org.apache.hop.core.ResultFile;
import org.apache.hop.core.annotations.Action;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.gui.plugin.GuiElementType;
import org.apache.hop.core.gui.plugin.GuiPlugin;
import org.apache.hop.core.gui.plugin.GuiWidgetElement;
import org.apache.hop.core.gui.plugin.GuiWidgetGroupType;
import org.apache.hop.core.logging.ILogChannel;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.core.vfs.HopVfs;
import org.apache.hop.i18n.BaseMessages;
import org.apache.hop.metadata.api.HopMetadataProperty;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.workflow.WorkflowMeta;
import org.apache.hop.workflow.action.ActionBase;
import org.apache.hop.workflow.action.IAction;

/**
 * Runs a report of IBM Cognos Analytics and writes its output to a file, in one of the formats of
 * Cognos Viewer: PDF, CSV, Excel, XML... The report is run through the REST interface of the Mashup
 * Service of the server (see {@link CognosClient}), with the account of a {@link CognosConnection},
 * the values of its prompts set in the action. The action waits for the end of the report, and
 * fails when the report fails.
 *
 * <p>The log level of the workflow tells what is logged: Basic the start and the end of the report,
 * Debug the calls of the server.
 */
@Action(
    id = ActionCognosRunReport.ID,
    name = "i18n::ActionCognosRunReport.Name",
    description = "i18n::ActionCognosRunReport.Description",
    categoryDescription = "i18n:org.apache.hop.workflow:ActionCategory.Category.Utility",
    image = "cognos-run-report.svg",
    keywords = "i18n::ActionCognosRunReport.Keywords",
    documentationUrl = "/workflow/actions/cognos-run-report.html")
@GuiPlugin
@Getter
@Setter
public class ActionCognosRunReport extends ActionBase implements IAction {

  private static final Class<?> PKG = ActionCognosRunReport.class;

  /** The plugin id, stored in the workflows. */
  public static final String ID = "COGNOS_RUN_REPORT";

  /** The output format of a new action. */
  public static final String DEFAULT_FORMAT = "PDF";

  /** The output formats of Cognos Viewer the CMS guide lists, offered in the dialog. */
  static final List<String> FORMATS =
      List.of("PDF", "CSV", "spreadsheetML", "xlsxData", "XLWA", "XML", "MHT");

  /**
   * Cognos Analytics fails a report asked in a format whose case differs from its name, such as
   * SpreadsheetML: a known format is sent as Cognos names it, any other as it is.
   *
   * @param format the output format, as typed
   * @return the name of the format for Cognos
   */
  static String formatName(String format) {
    String text = format.trim();
    return FORMATS.stream().filter(text::equalsIgnoreCase).findFirst().orElse(text);
  }

  /** The extension of the file of each output format. */
  static final Map<String, String> EXTENSIONS =
      Map.of(
          "PDF", "pdf",
          "CSV", "csv",
          "spreadsheetML", "xlsx",
          "xlsxData", "xlsx",
          "XLWA", "xls",
          "XML", "xml",
          "MHT", "mht");

  /**
   * The file name with the extension of an output format: a file without extension gets it, a file
   * with the extension of another format has it replaced. A file with another extension, or ending
   * with a variable, is kept as it is, as it is with a format that isn't known.
   *
   * @param filename the file name, may be empty
   * @param format the output format
   * @return the file name to write the output to
   */
  static String withExtension(String filename, String format) {
    String extension = EXTENSIONS.get(formatName(StringUtils.defaultString(format)));
    if (StringUtils.isBlank(filename) || extension == null || filename.endsWith("}")) {
      return filename;
    }
    int start = Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\')) + 1;
    int dot = filename.lastIndexOf('.');
    if (dot <= start) {
      return filename + "." + extension;
    }
    String current = filename.substring(dot + 1);
    if (EXTENSIONS.values().stream().anyMatch(current::equalsIgnoreCase)) {
      return filename.substring(0, dot + 1) + extension;
    }
    return filename;
  }

  /** How often the server is asked whether a running report has ended. */
  private static final long POLLING_MILLIS = 2_000;

  /** The parent of the widgets of the dialog, built from the annotated fields. */
  public static final String GUI_PLUGIN_ELEMENT_PARENT_ID = "ActionCognosRunReport.Dialog.Options";

  /** The id of the widget of the report, next to which the dialog adds its browse button. */
  public static final String WIDGET_ID_REPORT = "report";

  /** The id of the widget of the output format, the file following it with its extension. */
  public static final String WIDGET_ID_FORMAT = "outputFormat";

  /** The id of the widget of the file. */
  public static final String WIDGET_ID_FILENAME = "filename";

  /** The id of the table of the prompts, under which the dialog adds a button to get them. */
  public static final String WIDGET_ID_PROMPTS = "prompts";

  /** The tab of the report, the output and the file. */
  private static final String GROUP_GENERAL = "i18n::ActionCognosRunReport.Tab.General";

  /** The tab of the values of the prompts. */
  private static final String GROUP_PARAMETERS = "i18n::ActionCognosRunReport.Tab.Parameters";

  /** The name of the {@link CognosConnection}: the server and the account. */
  @GuiWidgetElement(
      id = "connection",
      order = "0100",
      type = GuiElementType.METADATA,
      metadata = CognosConnection.class,
      label = "i18n::ActionCognosRunReport.Connection.Label",
      toolTip = "i18n::ActionCognosRunReport.Connection.Tooltip",
      parentId = GUI_PLUGIN_ELEMENT_PARENT_ID,
      group = GROUP_GENERAL,
      groupOrder = "1",
      groupType = GuiWidgetGroupType.TABS)
  @HopMetadataProperty(key = "connection")
  private String connection;

  /** The path, the search path or the store ID of the report, may hold variables. */
  @GuiWidgetElement(
      id = WIDGET_ID_REPORT,
      order = "0200",
      type = GuiElementType.TEXT,
      label = "i18n::ActionCognosRunReport.Report.Label",
      toolTip = "i18n::ActionCognosRunReport.Report.Tooltip",
      parentId = GUI_PLUGIN_ELEMENT_PARENT_ID,
      group = GROUP_GENERAL,
      groupOrder = "1",
      groupType = GuiWidgetGroupType.TABS)
  @HopMetadataProperty(key = "report")
  private String report;

  /** The output format, such as PDF or CSV, may hold variables. */
  @GuiWidgetElement(
      id = WIDGET_ID_FORMAT,
      order = "0300",
      type = GuiElementType.COMBO,
      comboValuesMethod = "getOutputFormatChoices",
      label = "i18n::ActionCognosRunReport.OutputFormat.Label",
      toolTip = "i18n::ActionCognosRunReport.OutputFormat.Tooltip",
      parentId = GUI_PLUGIN_ELEMENT_PARENT_ID,
      group = GROUP_GENERAL,
      groupOrder = "1",
      groupType = GuiWidgetGroupType.TABS)
  @HopMetadataProperty(key = "output_format")
  private String outputFormat = DEFAULT_FORMAT;

  /** The file the output is written to, may hold variables, any VFS file. */
  @GuiWidgetElement(
      id = WIDGET_ID_FILENAME,
      order = "0400",
      type = GuiElementType.FILENAME,
      label = "i18n::ActionCognosRunReport.Filename.Label",
      toolTip = "i18n::ActionCognosRunReport.Filename.Tooltip",
      parentId = GUI_PLUGIN_ELEMENT_PARENT_ID,
      group = GROUP_GENERAL,
      groupOrder = "1",
      groupType = GuiWidgetGroupType.TABS)
  @HopMetadataProperty(key = "filename")
  private String filename;

  /** True to save a version of the output in the Content Store as well. */
  @GuiWidgetElement(
      id = "saveOutput",
      order = "0500",
      type = GuiElementType.CHECKBOX,
      label = "i18n::ActionCognosRunReport.SaveOutput.Label",
      toolTip = "i18n::ActionCognosRunReport.SaveOutput.Tooltip",
      parentId = GUI_PLUGIN_ELEMENT_PARENT_ID,
      group = GROUP_GENERAL,
      groupOrder = "1",
      groupType = GuiWidgetGroupType.TABS)
  @HopMetadataProperty(key = "save_output")
  private boolean saveOutput;

  /** True to add the file written to the result files of the action. */
  @GuiWidgetElement(
      id = "addFileToResult",
      order = "0600",
      type = GuiElementType.CHECKBOX,
      label = "i18n::ActionCognosRunReport.AddFileToResult.Label",
      toolTip = "i18n::ActionCognosRunReport.AddFileToResult.Tooltip",
      parentId = GUI_PLUGIN_ELEMENT_PARENT_ID,
      group = GROUP_GENERAL,
      groupOrder = "1",
      groupType = GuiWidgetGroupType.TABS)
  @HopMetadataProperty(key = "add_file_to_result")
  private boolean addFileToResult = true;

  /** The values of the prompts of the report. */
  @GuiWidgetElement(
      id = WIDGET_ID_PROMPTS,
      order = "0700",
      type = GuiElementType.TABLE,
      toolTip = "i18n::ActionCognosRunReport.Prompts.Tooltip",
      parentId = GUI_PLUGIN_ELEMENT_PARENT_ID,
      group = GROUP_PARAMETERS,
      groupOrder = "2",
      groupType = GuiWidgetGroupType.TABS,
      tableRows = 6)
  @HopMetadataProperty(groupKey = "prompts", key = "prompt")
  private List<CognosPrompt> prompts = new ArrayList<>();

  /** Creates the action, writing a PDF and adding it to the result files. */
  public ActionCognosRunReport() {
    this("");
  }

  /**
   * Creates the action, writing a PDF and adding it to the result files.
   *
   * @param name the name of the action
   */
  public ActionCognosRunReport(String name) {
    super(name, "");
  }

  /** {@inheritDoc} */
  @Override
  public ActionCognosRunReport clone() {
    ActionCognosRunReport copy = (ActionCognosRunReport) super.clone();
    copy.prompts = new ArrayList<>();
    for (CognosPrompt prompt : prompts) {
      copy.prompts.add(new CognosPrompt(prompt));
    }
    return copy;
  }

  /**
   * The formats offered in the dialog, the one set first when it isn't among them.
   *
   * @param log the log channel
   * @param metadataProvider the metadata provider
   * @return the output formats
   */
  public List<String> getOutputFormatChoices(
      ILogChannel log, IHopMetadataProvider metadataProvider) {
    List<String> choices = new ArrayList<>(FORMATS);
    if (StringUtils.isNotBlank(outputFormat) && !choices.contains(outputFormat)) {
      choices.addFirst(outputFormat);
    }
    return choices;
  }

  /** {@inheritDoc} The action succeeds or fails, so that success and failure hops are followed. */
  @Override
  public boolean isEvaluation() {
    return true;
  }

  /** {@inheritDoc} A hop drawn from the action is a success hop, skipped when the report fails. */
  @Override
  public boolean isUnconditional() {
    return false;
  }

  /** {@inheritDoc} The connection, the report, the output format and the file are needed. */
  @Override
  public void check(
      List<ICheckResult> remarks,
      WorkflowMeta workflowMeta,
      IVariables variables,
      IHopMetadataProvider metadataProvider) {
    checkNotBlank(remarks, connection, "NoConnection");
    checkNotBlank(remarks, report, "NoReport");
    checkNotBlank(remarks, outputFormat, "NoFormat");
    checkNotBlank(remarks, filename, "NoFile");
  }

  private void checkNotBlank(List<ICheckResult> remarks, String value, String key) {
    if (StringUtils.isBlank(value)) {
      remarks.add(
          new CheckResult(
              ICheckResult.TYPE_RESULT_ERROR,
              BaseMessages.getString(PKG, "ActionCognosRunReport.Check." + key),
              this));
    }
  }

  /**
   * {@inheritDoc} Logs on, runs the report, writes its output to the file and logs off: fails when
   * the report can't be run, or the workflow is stopped meanwhile. The file isn't kept when the
   * report fails.
   */
  @Override
  public Result execute(Result result, int nr) {
    result.setResult(false);
    String reportName = resolve(report);
    try {
      String connectionName = resolve(connection);
      String format = resolve(outputFormat);
      String file = resolve(filename);
      if (StringUtils.isAnyBlank(connectionName, reportName, format, file)) {
        throw new HopException(BaseMessages.getString(PKG, "ActionCognosRunReport.Error.Missing"));
      }
      CognosConnection cognosConnection =
          CognosConnection.load(getMetadataProvider(), connectionName);
      FileObject fileObject = HopVfs.getFileObject(file, this);
      result.setResult(run(cognosConnection, reportName, formatName(format), fileObject));
      if (result.isResult() && addFileToResult) {
        ResultFile resultFile =
            new ResultFile(
                ResultFile.FILE_TYPE_GENERAL,
                fileObject,
                parentWorkflow == null ? null : parentWorkflow.getWorkflowName(),
                toString());
        result.getResultFiles().put(resultFile.getFile().toString(), resultFile);
      }
    } catch (HopException e) {
      logError(BaseMessages.getString(PKG, "ActionCognosRunReport.Error.Report", reportName), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    if (!result.isResult()) {
      result.increaseErrors(1);
    }
    return result;
  }

  /**
   * Runs the report into the file.
   *
   * @return true when the output is written, false when the workflow is stopped
   */
  private boolean run(
      CognosConnection cognosConnection, String reportName, String format, FileObject fileObject)
      throws HopException, InterruptedException {
    try (CognosClient cognos = cognosConnection.createClient(this, getLogChannel())) {
      cognos.logon();
      logBasic(
          BaseMessages.getString(PKG, "ActionCognosRunReport.Log.Started", reportName, format));
      boolean isWritten = write(cognos, reportName, format, fileObject);
      if (isWritten) {
        logBasic(
            BaseMessages.getString(
                PKG,
                "ActionCognosRunReport.Log.Ended",
                reportName,
                HopVfs.getFriendlyURI(fileObject)));
      } else {
        logError(BaseMessages.getString(PKG, "ActionCognosRunReport.Error.Stopped", reportName));
      }
      return isWritten;
    }
  }

  /**
   * Writes the output of the report to the file, deleted when the report fails or is stopped. A
   * file already there is kept when the logon fails, before this is called.
   */
  private boolean write(
      CognosClient cognos, String reportName, String format, FileObject fileObject)
      throws HopException, InterruptedException {
    boolean isWritten = false;
    try {
      fileObject.getParent().createFolder();
      try (OutputStream out = HopVfs.getOutputStream(fileObject, false)) {
        isWritten =
            cognos.runReport(
                reportName,
                format,
                resolvePrompts(),
                saveOutput,
                out,
                POLLING_MILLIS,
                () -> parentWorkflow != null && parentWorkflow.isStopped());
      }
      return isWritten;
    } catch (IOException e) {
      throw new HopException(
          BaseMessages.getString(
              PKG, "ActionCognosRunReport.Error.File", HopVfs.getFriendlyURI(fileObject)),
          e);
    } finally {
      if (!isWritten) {
        deleteQuietly(fileObject);
      }
    }
  }

  /** The prompts with a name, their name and value resolved. */
  List<Map.Entry<String, String>> resolvePrompts() {
    return CognosPrompt.resolveAll(prompts, this);
  }

  private void deleteQuietly(FileObject fileObject) {
    try {
      fileObject.delete();
    } catch (IOException e) {
      logDebug(e.getMessage());
    }
  }
}
