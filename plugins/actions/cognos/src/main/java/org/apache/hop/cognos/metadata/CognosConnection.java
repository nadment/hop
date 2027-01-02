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

package org.apache.hop.cognos.metadata;

import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.apache.commons.lang3.StringUtils;
import org.apache.hop.cognos.CognosClient;
import org.apache.hop.cognos.CognosSoapClient;
import org.apache.hop.core.Const;
import org.apache.hop.core.encryption.Encr;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.gui.plugin.GuiElementType;
import org.apache.hop.core.gui.plugin.GuiPlugin;
import org.apache.hop.core.gui.plugin.GuiWidgetElement;
import org.apache.hop.core.gui.plugin.GuiWidgetGroupType;
import org.apache.hop.core.logging.ILogChannel;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.i18n.BaseMessages;
import org.apache.hop.metadata.api.HopMetadata;
import org.apache.hop.metadata.api.HopMetadataBase;
import org.apache.hop.metadata.api.HopMetadataCategory;
import org.apache.hop.metadata.api.HopMetadataProperty;
import org.apache.hop.metadata.api.IHopMetadata;
import org.apache.hop.metadata.api.IHopMetadataProvider;

/**
 * Where a Cognos Analytics server is, and the account its reports and jobs are run with: defined
 * once and referenced by name from the Cognos Analytics actions, as a database connection is. The
 * server is called through the REST interface of its Mashup Service (see {@link CognosClient}), and
 * through its SOAP interface for the jobs and the lists of the Content Store (see {@link
 * CognosSoapClient}). All the fields may hold variables, resolved by the action.
 */
@Getter
@Setter
@GuiPlugin
@HopMetadata(
    key = "cognos-connection",
    name = "i18n::CognosConnection.Name",
    description = "i18n::CognosConnection.Description",
    image = "cognos.svg",
    category = HopMetadataCategory.CONNECTIONS,
    documentationUrl = "/metadata-types/cognos-connection.html")
public class CognosConnection extends HopMetadataBase implements IHopMetadata {

  private static final Class<?> PKG = CognosConnection.class;

  /** The URL of the dispatcher by default, on the host running Hop. */
  public static final String DEFAULT_URL = "http://localhost:9300/bi/v1/disp";

  private static final String PARENT = CognosConnectionEditor.GUI_PLUGIN_ELEMENT_PARENT_ID;

  private static final String GROUP_OPTIONS = "i18n::CognosConnection.Group.Options";

  /** The URL of the dispatcher or of the gateway, ending with {@code /bi/v1/disp}. */
  @GuiWidgetElement(
      id = "url",
      order = "0100",
      parentId = PARENT,
      type = GuiElementType.TEXT,
      label = "i18n::CognosConnection.Url.Label",
      toolTip = "i18n::CognosConnection.Url.Tooltip",
      groupType = GuiWidgetGroupType.BOXES,
      group = GROUP_OPTIONS)
  @HopMetadataProperty(key = "url")
  private String url = DEFAULT_URL;

  /** The id of the authentication namespace, empty when the server has one only. */
  @GuiWidgetElement(
      id = "namespace",
      order = "0200",
      parentId = PARENT,
      type = GuiElementType.TEXT,
      label = "i18n::CognosConnection.Namespace.Label",
      toolTip = "i18n::CognosConnection.Namespace.Tooltip",
      groupType = GuiWidgetGroupType.BOXES,
      group = GROUP_OPTIONS)
  @HopMetadataProperty(key = "namespace")
  private String namespace;

  /** The user the reports are run with, empty for an anonymous access. */
  @GuiWidgetElement(
      id = "username",
      order = "0300",
      parentId = PARENT,
      type = GuiElementType.TEXT,
      label = "i18n::CognosConnection.Username.Label",
      toolTip = "i18n::CognosConnection.Username.Tooltip",
      groupType = GuiWidgetGroupType.BOXES,
      group = GROUP_OPTIONS)
  @HopMetadataProperty(key = "username")
  private String username;

  /** The password of the user, stored encrypted. */
  @GuiWidgetElement(
      id = "password",
      order = "0400",
      parentId = PARENT,
      type = GuiElementType.TEXT,
      password = true,
      label = "i18n::CognosConnection.Password.Label",
      toolTip = "i18n::CognosConnection.Password.Tooltip",
      groupType = GuiWidgetGroupType.BOXES,
      group = GROUP_OPTIONS)
  @HopMetadataProperty(key = "password", password = true)
  private String password;

  /** Creates a connection to the dispatcher of this host, with an anonymous access. */
  public CognosConnection() {
    super();
  }

  /**
   * Creates a connection.
   *
   * @param name the name of the connection
   * @param url the URL of the dispatcher or of the gateway
   * @param namespace the id of the authentication namespace, empty when the server has one only
   * @param username the user, empty for an anonymous access
   * @param password the password of the user
   */
  public CognosConnection(
      String name, String url, String namespace, String username, String password) {
    super(name);
    this.url = url;
    this.namespace = namespace;
    this.username = username;
    this.password = password;
  }

  /**
   * Loads a connection.
   *
   * @param metadataProvider the metadata holding it
   * @param name its name, resolved
   * @return the connection
   * @throws HopException if it can't be found
   */
  public static CognosConnection load(IHopMetadataProvider metadataProvider, String name)
      throws HopException {
    CognosConnection connection = metadataProvider.getSerializer(CognosConnection.class).load(name);
    if (connection == null) {
      throw new HopException(BaseMessages.getString(PKG, "CognosConnection.Error.NotFound", name));
    }
    return connection;
  }

  /**
   * Creates a client of the server, not logged on yet.
   *
   * @param variables resolves the variables of the fields
   * @param log logs the calls at the debug level
   * @return the client
   * @throws HopException if the URL isn't set or isn't valid
   */
  public CognosClient createClient(IVariables variables, ILogChannel log) throws HopException {
    return new CognosClient(
        resolveUrl(variables),
        variables.resolve(namespace),
        variables.resolve(username),
        Encr.decryptPasswordOptionallyEncrypted(variables.resolve(password)),
        log);
  }

  /**
   * Lists the parameters of a job: the prompts of the reports its steps run, those of the jobs its
   * steps run included. The steps are read through the SOAP interface, then the prompt page of each
   * report through the Mashup Service, as for a report.
   *
   * @param variables resolves the variables of the fields
   * @param log logs the calls at the debug level
   * @param job the search path, the store ID or the path of the job
   * @param onReport told each report before its prompts are read, by its path as the portal shows
   *     it, with the progress
   * @return the names of the parameters, each once, in the order of the steps
   * @throws HopException if the server can't be called, refuses the job, or no report can be read
   */
  public List<String> getJobPromptNames(
      IVariables variables, ILogChannel log, String job, CognosClient.ReportListener onReport)
      throws HopException {
    List<String> steps;
    try (CognosSoapClient cognos = createSoapClient(variables, log)) {
      cognos.logon();
      steps = cognos.listJobSteps(job);
    }
    try (CognosClient cognos = createClient(variables, log)) {
      cognos.logon();
      return cognos.getPromptNames(
          steps,
          (report, read, total) -> onReport.reading(CognosSoapClient.labelOf(report), read, total));
    }
  }

  /**
   * Creates a client of the SOAP interface of the server, not logged on yet: to run jobs, and to
   * list the Content Store in one query.
   *
   * @param variables resolves the variables of the fields
   * @param log logs the calls at the debug level
   * @return the client
   * @throws HopException if the URL isn't set or isn't valid
   */
  public CognosSoapClient createSoapClient(IVariables variables, ILogChannel log)
      throws HopException {
    return new CognosSoapClient(
        resolveUrl(variables),
        variables.resolve(namespace),
        variables.resolve(username),
        Encr.decryptPasswordOptionallyEncrypted(variables.resolve(password)),
        log);
  }

  private String resolveUrl(IVariables variables) throws HopException {
    String resolvedUrl = variables.resolve(url);
    if (StringUtils.isBlank(resolvedUrl)) {
      throw new HopException(
          BaseMessages.getString(PKG, "CognosConnection.Error.Url", Const.NVL(getName(), "")));
    }
    return resolvedUrl;
  }
}
