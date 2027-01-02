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
import org.apache.hop.core.Const;
import org.apache.hop.core.gui.plugin.GuiTableColumn;
import org.apache.hop.core.gui.plugin.GuiTableColumnType;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.metadata.api.HopMetadataProperty;

/** The value of a prompt of a report, sent to Cognos Analytics as {@code p_<name>=<value>}. */
@Getter
@Setter
public class CognosPrompt {

  /** The name of the prompt parameter, without the {@code p_} prefix. */
  @HopMetadataProperty
  @GuiTableColumn(
      order = "10",
      type = GuiTableColumnType.TEXT,
      label = "i18n::ActionCognosRunReport.Prompt.Name.Label")
  private String name;

  /** Its value, a range being {@code start:end}; may hold variables. */
  @HopMetadataProperty
  @GuiTableColumn(
      order = "20",
      type = GuiTableColumnType.TEXT,
      label = "i18n::ActionCognosRunReport.Prompt.Value.Label")
  private String value;

  /** Creates a prompt without name nor value. */
  public CognosPrompt() {}

  /**
   * Creates a prompt.
   *
   * @param name the name of the prompt parameter
   * @param value its value
   */
  public CognosPrompt(String name, String value) {
    this.name = name;
    this.value = value;
  }

  /**
   * Copies a prompt.
   *
   * @param other the prompt to copy
   */
  public CognosPrompt(CognosPrompt other) {
    this(other.name, other.value);
  }

  /**
   * @param prompts the prompts, of a report or of a job
   * @param variables resolves their names and values
   * @return the prompts with a name, their name and value resolved
   */
  static List<Map.Entry<String, String>> resolveAll(
      List<CognosPrompt> prompts, IVariables variables) {
    List<Map.Entry<String, String>> resolved = new ArrayList<>();
    for (CognosPrompt prompt : prompts) {
      String name = StringUtils.trimToEmpty(variables.resolve(prompt.getName()));
      if (!name.isEmpty()) {
        resolved.add(Map.entry(name, Const.NVL(variables.resolve(prompt.getValue()), "")));
      }
    }
    return resolved;
  }
}
