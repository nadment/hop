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

class ActionCognosRunJobTest {

  private static final String JOB = "/content/jobDefinition[@name='Nightly']";

  private Server server;

  private String url;

  /** The status the history of the run gives. */
  private String historyStatus = "succeeded";

  /** The operations called, in order. */
  private final List<String> operations = new ArrayList<>();

  private MemoryMetadataProvider metadataProvider;

  private ActionCognosRunJob action;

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
              protected void doPost(HttpServletRequest request, HttpServletResponse response)
                  throws IOException {
                String body = new String(request.getInputStream().readAllBytes(), UTF_8);
                String operation = body.replaceAll("(?s).*<SOAP-ENV:Body><op:(\\w+).*", "$1");
                operations.add(operation);
                String answer =
                    switch (operation) {
                      case "run" ->
                          "<result><details><item><eventID>e1</eventID></item></details>"
                              + "<status>conversationComplete</status></result>";
                      case "query" ->
                          body.contains("historyDetail")
                              ? "<result><item><detail><value>Step failed</value></detail>"
                                  + "<severity><value>error</value></severity></item></result>"
                              : "<result><item><searchPath><value>"
                                  + "/content/jobDefinition/history</value></searchPath>"
                                  + "<eventID><value>e1</value></eventID><status><value>"
                                  + historyStatus
                                  + "</value></status></item></result>";
                      default -> "";
                    };
                response.setContentType("text/xml");
                response
                    .getWriter()
                    .write(
                        "<e:Envelope xmlns:e=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                            + (operation.equals("logon")
                                ? "<e:Header><biBusHeader><id>p</id></biBusHeader></e:Header>"
                                : "")
                            + "<e:Body><r>"
                            + answer
                            + "</r></e:Body></e:Envelope>");
              }
            }),
        "/bi/v1/disp");
    server.setHandler(context);
    server.start();
    url =
        "http://localhost:"
            + ((ServerConnector) server.getConnectors()[0]).getLocalPort()
            + "/bi/v1/disp";

    metadataProvider = new MemoryMetadataProvider();
    metadataProvider
        .getSerializer(CognosConnection.class)
        .save(new CognosConnection("CA", url, "", "hop", "secret"));
    action = new ActionCognosRunJob("Cognos job");
    action.setMetadataProvider(metadataProvider);
    action.setConnection("CA");
    action.setJob("${JOB}");
    action.setPollingSeconds("0.001");
    action.getParameters().add(new CognosPrompt("p_Year", "2027"));
    action.setVariable("JOB", JOB);
  }

  @AfterEach
  void stopServer() throws Exception {
    server.stop();
  }

  /** A failed job must follow the failure hop, and skip the hops drawn from the action. */
  @Test
  void aFailedJobFollowsTheFailureHop() {
    assertTrue(action.isEvaluation());
    assertFalse(action.isUnconditional());
  }

  @Test
  void aSucceededJobSucceeds() {
    Result result = action.execute(new Result(), 0);

    assertTrue(result.getResult());
    assertEquals(0, result.getNrErrors());
    assertEquals(List.of("logon", "run", "query", "logoff"), operations);
  }

  @Test
  void aFailedJobFails() {
    historyStatus = "failed";

    Result result = action.execute(new Result(), 0);

    assertFalse(result.getResult());
    assertEquals(1, result.getNrErrors());
    // The details of the history are read to tell why
    assertEquals(List.of("logon", "run", "query", "query", "logoff"), operations);
  }

  @Test
  void aJobNotWaitedForSucceedsOnceSubmitted() {
    historyStatus = "failed";
    action.setWaitForEnd(false);

    Result result = action.execute(new Result(), 0);

    assertTrue(result.getResult());
    assertEquals(List.of("logon", "run", "logoff"), operations);
  }

  @Test
  void aJobWithoutConnectionFails() {
    action.setConnection("Missing");

    Result result = action.execute(new Result(), 0);

    assertFalse(result.getResult());
    assertEquals(1, result.getNrErrors());
    assertTrue(operations.isEmpty());
  }

  @Test
  void theCheckTellsWhatIsMissing() {
    ActionCognosRunJob empty = new ActionCognosRunJob();
    empty.setPollingSeconds("soon");
    List<ICheckResult> remarks = new ArrayList<>();

    empty.check(remarks, null, empty, metadataProvider);

    assertEquals(3, remarks.size());
    assertTrue(remarks.stream().allMatch(r -> r.getType() == ICheckResult.TYPE_RESULT_ERROR));

    // A variable is only known at run time
    remarks.clear();
    action.setPollingSeconds("${POLLING}");
    action.check(remarks, null, action, metadataProvider);
    assertTrue(remarks.isEmpty(), remarks::toString);
  }

  @Test
  void thePollingIntervalIsAPositiveNumberOfSeconds() {
    assertEquals(10_000, ActionCognosRunJob.pollingMillis("10"));
    assertEquals(500, ActionCognosRunJob.pollingMillis(" 0.5 "));
    assertEquals(-1, ActionCognosRunJob.pollingMillis("0"));
    assertEquals(-1, ActionCognosRunJob.pollingMillis("soon"));
  }

  @Test
  void aCloneHasItsOwnParameters() {
    ActionCognosRunJob copy = action.clone();

    assertNotSame(action.getParameters(), copy.getParameters());
    assertNotSame(action.getParameters().getFirst(), copy.getParameters().getFirst());
    assertEquals(
        List.of(Map.entry("p_Year", "2027")),
        copy.resolveParameters().stream().map(e -> Map.entry(e.getKey(), e.getValue())).toList());
  }
}
