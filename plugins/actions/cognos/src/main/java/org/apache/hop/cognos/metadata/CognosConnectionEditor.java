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

import java.lang.reflect.InvocationTargetException;
import org.apache.hop.cognos.CognosClient;
import org.apache.hop.core.Const;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.gui.plugin.GuiPlugin;
import org.apache.hop.core.logging.LogChannel;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.i18n.BaseMessages;
import org.apache.hop.ui.core.PropsUi;
import org.apache.hop.ui.core.dialog.BaseDialog;
import org.apache.hop.ui.core.dialog.ErrorDialog;
import org.apache.hop.ui.core.dialog.ProgressMonitorDialog;
import org.apache.hop.ui.core.gui.GuiCompositeWidgets;
import org.apache.hop.ui.core.gui.GuiCompositeWidgetsAdapter;
import org.apache.hop.ui.core.metadata.MetadataEditor;
import org.apache.hop.ui.core.metadata.MetadataManager;
import org.apache.hop.ui.core.widget.NamingSchemeTypes;
import org.apache.hop.ui.core.widget.TextVar;
import org.apache.hop.ui.hopgui.HopGui;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.FormAttachment;
import org.eclipse.swt.layout.FormData;
import org.eclipse.swt.layout.FormLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;

/**
 * Edits a {@link CognosConnection}: its name, then the widgets built from the annotated fields. The
 * button at the bottom tests the connection: it logs on and off.
 */
@GuiPlugin(description = "Editor for Cognos Analytics connection metadata")
public class CognosConnectionEditor extends MetadataEditor<CognosConnection> {

  private static final Class<?> PKG = CognosConnection.class;

  /** The parent of the widgets built from the annotated fields of the connection. */
  public static final String GUI_PLUGIN_ELEMENT_PARENT_ID =
      "CognosConnectionEditor-GuiWidgetsParent";

  private TextVar wName;

  private Composite wWidgetsComposite;

  private GuiCompositeWidgets guiCompositeWidgets;

  /**
   * Creates the editor, as the metadata perspective does.
   *
   * @param hopGui the Hop GUI
   * @param manager the manager of the Cognos Analytics connections
   * @param metadata the connection to edit
   */
  public CognosConnectionEditor(
      HopGui hopGui, MetadataManager<CognosConnection> manager, CognosConnection metadata) {
    super(hopGui, manager, metadata);
  }

  /** {@inheritDoc} */
  @Override
  public void createControl(Composite parent) {
    PropsUi props = PropsUi.getInstance();
    int middle = props.getMiddlePct();
    int margin = PropsUi.getMargin() + 2;

    Label wIcon = new Label(parent, SWT.RIGHT);
    wIcon.setImage(getImage());
    FormData fdlIcon = new FormData();
    fdlIcon.top = new FormAttachment(0, 0);
    fdlIcon.right = new FormAttachment(100, 0);
    wIcon.setLayoutData(fdlIcon);
    PropsUi.setLook(wIcon);

    Label wlName = new Label(parent, SWT.RIGHT);
    PropsUi.setLook(wlName);
    wlName.setText(BaseMessages.getString(PKG, "CognosConnection.Name.Label"));
    FormData fdlName = new FormData();
    fdlName.top = new FormAttachment(0, margin);
    fdlName.left = new FormAttachment(0, 0);
    fdlName.right = new FormAttachment(middle, -margin);
    wlName.setLayoutData(fdlName);
    wName =
        new TextVar(hopGui.getVariables(), parent, SWT.SINGLE | SWT.LEFT | SWT.BORDER)
            .asNameField(NamingSchemeTypes.HOP_METADATA);
    PropsUi.setLook(wName);
    FormData fdName = new FormData();
    fdName.top = new FormAttachment(wlName, 0, SWT.CENTER);
    fdName.left = new FormAttachment(middle, 0);
    fdName.right = new FormAttachment(wIcon, -margin);
    wName.setLayoutData(fdName);

    wWidgetsComposite = new Composite(parent, SWT.NONE);
    PropsUi.setLook(wWidgetsComposite);
    wWidgetsComposite.setLayout(new FormLayout());
    FormData fdWidgetsComposite = new FormData();
    fdWidgetsComposite.top = new FormAttachment(wName, margin);
    fdWidgetsComposite.left = new FormAttachment(0, 0);
    fdWidgetsComposite.right = new FormAttachment(100, 0);
    fdWidgetsComposite.bottom = new FormAttachment(100, 0);
    wWidgetsComposite.setLayoutData(fdWidgetsComposite);

    guiCompositeWidgets = new GuiCompositeWidgets(manager.getVariables());
    guiCompositeWidgets.createCompositeWidgets(
        metadata, null, wWidgetsComposite, GUI_PLUGIN_ELEMENT_PARENT_ID, wName);
    guiCompositeWidgets.setWidgetsListener(
        new GuiCompositeWidgetsAdapter() {
          @Override
          public void widgetModified(
              GuiCompositeWidgets compositeWidgets, Control changedWidget, String widgetId) {
            setChanged();
          }
        });

    setWidgetsContent();
    resetChanged();
    wName.addModifyListener(e -> setChanged());
  }

  /** {@inheritDoc} */
  @Override
  public void setWidgetsContent() {
    wName.setText(Const.NVL(getMetadata().getName(), ""));
    guiCompositeWidgets.setWidgetsContents(
        metadata, wWidgetsComposite, GUI_PLUGIN_ELEMENT_PARENT_ID);
  }

  /** {@inheritDoc} */
  @Override
  public void getWidgetsContent(CognosConnection meta) {
    meta.setName(wName.getText());
    guiCompositeWidgets.getWidgetsContents(meta, GUI_PLUGIN_ELEMENT_PARENT_ID);
  }

  /** {@inheritDoc} Tests the connection. */
  @Override
  public Button[] createButtonsForButtonBar(Composite parent) {
    Button wTest = new Button(parent, SWT.PUSH);
    wTest.setText(BaseMessages.getString(PKG, "CognosConnectionEditor.Test.Label"));
    wTest.setToolTipText(BaseMessages.getString(PKG, "CognosConnectionEditor.Test.Tooltip"));
    wTest.addListener(SWT.Selection, e -> test());
    return new Button[] {wTest};
  }

  /**
   * Logs on and off with the connection as it is in the editor, not saved yet, as the action does
   * before and after running a report. The calls run out of the UI thread, behind a progress
   * dialog: a slow server doesn't freeze Hop GUI.
   */
  private void test() {
    Shell shell = hopGui.getShell();
    String title = BaseMessages.getString(PKG, "CognosConnectionEditor.Test.Title");
    CognosConnection connection = new CognosConnection();
    getWidgetsContent(connection);
    IVariables variables = manager.getVariables();
    try {
      new ProgressMonitorDialog(shell)
          .run(
              false,
              monitor -> {
                monitor.beginTask(title, 1);
                try (CognosClient cognos = connection.createClient(variables, LogChannel.UI)) {
                  cognos.logon();
                } catch (HopException | RuntimeException | Error e) {
                  // Else the progress dialog would end its worker silently. No monitor.done():
                  // it would close the dialog before the error is passed on.
                  throw new InvocationTargetException(e);
                }
              });
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return;
    } catch (Exception e) {
      Throwable error =
          e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
      new ErrorDialog(
          shell, title, BaseMessages.getString(PKG, "CognosConnectionEditor.Test.Error"), error);
      return;
    }
    BaseDialog.openMessageBox(
        shell,
        title,
        BaseMessages.getString(
            PKG, "CognosConnectionEditor.Test.Success", variables.resolve(connection.getUrl())),
        SWT.OK | SWT.ICON_INFORMATION);
  }

  /** {@inheritDoc} */
  @Override
  public boolean setFocus() {
    if (wName == null || wName.isDisposed()) {
      return false;
    }
    return wName.setFocus();
  }
}
