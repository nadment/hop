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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.hop.cognos.metadata.CognosConnection;
import org.apache.hop.core.HopClientEnvironment;
import org.apache.hop.core.ICheckResult;
import org.apache.hop.core.Result;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.metadata.serializer.memory.MemoryMetadataProvider;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ActionCognosRunReportTest {

  @TempDir Path folder;

  private Server server;

  private String url;

  /** The HTTP status the fake server answers the report with. */
  private int reportStatus = 200;

  private MemoryMetadataProvider metadataProvider;

  private ActionCognosRunReport action;

  @BeforeAll
  static void initHop() throws HopException {
    HopClientEnvironment.init();
  }

  @BeforeEach
  void createAction() throws Exception {
    server = new Server(0);
    ServletContextHandler context = new ServletContextHandler("/");
    context.addServlet(
        new ServletHolder(
            new HttpServlet() {
              @Override
              protected void service(HttpServletRequest request, HttpServletResponse response)
                  throws IOException {
                if (request.getPathInfo().equals("/auth/logon")) {
                  response.setContentType("text/xml");
                  response.getWriter().write("<accountInfo><accountID>a</accountID></accountInfo>");
                } else if (request.getPathInfo().startsWith("/outputFormat/")) {
                  response.setStatus(reportStatus);
                  response.getWriter().write("Year;" + request.getParameter("p_Year"));
                }
              }
            }),
        "/bi/v1/disp/rds/*");
    server.setHandler(context);
    server.start();
    url =
        "http://localhost:"
            + ((ServerConnector) server.getConnectors()[0]).getLocalPort()
            + "/bi/v1/disp";

    metadataProvider = new MemoryMetadataProvider();
    action = new ActionCognosRunReport("Cognos");
    action.setMetadataProvider(metadataProvider);
    action.setReport("Public Folders/Sales/Orders");
    action.setOutputFormat("CSV");
    action.setFilename(folder.resolve("out/orders.csv").toString());
    action.getPrompts().add(new CognosPrompt("Year", "${YEAR}"));
    action.getPrompts().add(new CognosPrompt("", "ignored"));
    action.setVariable("YEAR", "2024");
  }

  @AfterEach
  void stopServer() throws Exception {
    server.stop();
  }

  /** A failed report must follow the failure hop, and skip the hops drawn from the action. */
  @Test
  void testRoutesOnResult() {
    assertTrue(action.isEvaluation());
    assertFalse(action.isUnconditional());
  }

  @Test
  void testWritesTheOutputAndAddsItToTheResult() throws Exception {
    metadataProvider
        .getSerializer(CognosConnection.class)
        .save(new CognosConnection("CA", url, "", "hop", "secret"));
    action.setConnection("CA");

    Result result = action.execute(new Result(), 0);

    assertTrue(result.getResult());
    assertEquals(0, result.getNrErrors());
    assertEquals("Year;2024", Files.readString(folder.resolve("out/orders.csv"), UTF_8));
    assertEquals(1, result.getResultFiles().size());
  }

  @Test
  void testDeletesTheFileWhenTheReportFails() throws HopException {
    metadataProvider
        .getSerializer(CognosConnection.class)
        .save(new CognosConnection("CA", url, "", "hop", "secret"));
    action.setConnection("CA");
    reportStatus = 500;

    assertFails(action.execute(new Result(), 0));
    assertFalse(Files.exists(folder.resolve("out/orders.csv")));
  }

  @Test
  void testFailsWithoutConnectionReportOrFile() {
    assertFails(action.execute(new Result(), 0));

    action.setConnection("Unknown");
    assertFails(action.execute(new Result(), 0));
  }

  @Test
  void testFailsWithoutUrl() throws HopException {
    metadataProvider
        .getSerializer(CognosConnection.class)
        .save(new CognosConnection("CA", "", "", "hop", "secret"));
    action.setConnection("CA");

    assertFails(action.execute(new Result(), 0));
  }

  @Test
  void testPromptsWithoutNameAreSkipped() {
    assertEquals(List.of(Map.entry("Year", "2024")), action.resolvePrompts());
  }

  @Test
  void testCloneCopiesThePrompts() {
    ActionCognosRunReport copy = action.clone();

    assertEquals(2, copy.getPrompts().size());
    assertNotSame(action.getPrompts().get(0), copy.getPrompts().get(0));
  }

  @Test
  void testOffersTheFormatSet() {
    action.setOutputFormat("${FORMAT}");

    List<String> choices = action.getOutputFormatChoices(null, metadataProvider);

    assertEquals("${FORMAT}", choices.get(0));
    assertTrue(choices.contains("PDF"));
  }

  @Test
  void aKnownFormatIsSentAsCognosNamesIt() {
    assertEquals("spreadsheetML", ActionCognosRunReport.formatName(" SpreadsheetML "));
    assertEquals("PDF", ActionCognosRunReport.formatName("pdf"));
    assertEquals("HTML", ActionCognosRunReport.formatName("HTML"));
  }

  @Test
  void aReportWithoutFormatFails() {
    action.setOutputFormat(" ");

    assertFails(action.execute(new Result(), 0));
    assertFalse(Files.exists(folder.resolve("out/orders.csv")));
  }

  @Test
  void theCheckTellsWhatIsMissing() {
    ActionCognosRunReport empty = new ActionCognosRunReport();
    empty.setConnection("");
    empty.setReport(" ");
    empty.setOutputFormat("");
    empty.setFilename(null);
    List<ICheckResult> remarks = new ArrayList<>();
    empty.check(remarks, null, null, null);
    // Each one missing is an error
    assertEquals(
        List.of(
            ICheckResult.TYPE_RESULT_ERROR,
            ICheckResult.TYPE_RESULT_ERROR,
            ICheckResult.TYPE_RESULT_ERROR,
            ICheckResult.TYPE_RESULT_ERROR),
        remarks.stream().map(ICheckResult::getType).toList());

    ActionCognosRunReport complete = new ActionCognosRunReport();
    complete.setConnection("Cognos");
    complete.setReport("Team Content/Sales/Orders");
    complete.setOutputFormat("PDF");
    complete.setFilename("orders.pdf");
    remarks.clear();
    complete.check(remarks, null, null, null);
    assertTrue(remarks.isEmpty(), remarks::toString);
  }

  @Test
  void theFileFollowsTheFormatWithItsExtension() {
    // No extension: it is added
    assertEquals("out/orders.pdf", ActionCognosRunReport.withExtension("out/orders", "PDF"));
    // The extension of another format: it is replaced, whatever the case
    assertEquals(
        "out/orders.xlsx", ActionCognosRunReport.withExtension("out/orders.PDF", "SpreadsheetML"));
    // A dot in a folder isn't an extension
    assertEquals(
        "C:\\out\\v1.2\\orders.csv",
        ActionCognosRunReport.withExtension("C:\\out\\v1.2\\orders", "CSV"));
    // Kept: another extension, a variable, no file, a format not known
    assertEquals("orders.txt", ActionCognosRunReport.withExtension("orders.txt", "CSV"));
    assertEquals("${OUTPUT}", ActionCognosRunReport.withExtension("${OUTPUT}", "CSV"));
    assertEquals("", ActionCognosRunReport.withExtension("", "CSV"));
    assertEquals("orders.pdf", ActionCognosRunReport.withExtension("orders.pdf", "HTML"));
  }

  private static void assertFails(Result result) {
    assertFalse(result.getResult());
    assertEquals(1, result.getNrErrors());
  }
}
