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

package org.apache.hop.cognos;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.hop.cognos.CognosSoapClient.JobEntry;
import org.apache.hop.cognos.CognosSoapClient.JobRun;
import org.apache.hop.cognos.CognosSoapClient.ReportEntry;
import org.apache.hop.core.HopClientEnvironment;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.logging.LogChannel;
import org.apache.hop.core.xml.XmlHandler;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/** Calls a fake BI Bus answering as the WSDL of Cognos Analytics describes its SOAP interface. */
class CognosSoapClientTest {

  private static final String PASSWORD = "s&cr<t";

  private static final String PASSPORT = "passport-1";

  private static final String JOB = "/content/folder[@name='Sales']/jobDefinition[@name='Nightly']";

  /** A job run by a step of the job. */
  private static final String SUB_JOB = "/content/folder[@name='Sales']/jobDefinition[@name='Sub']";

  private Server server;

  private String url;

  /** The calls received: {@code <SOAP action> <operation>}. */
  private final List<String> calls = new ArrayList<>();

  /** The body of the last call of each operation. */
  private final Map<String, String> bodies = new HashMap<>();

  /** How many times the job service answers that it is still working. */
  private int workingReplies = 1;

  /** The statuses the history of the run gives, one a read, the last one kept. */
  private List<String> historyStatuses = new ArrayList<>(List.of("executing", "succeeded"));

  @BeforeAll
  static void initHop() throws HopException {
    HopClientEnvironment.init();
  }

  @BeforeEach
  void startServer() throws Exception {
    server = new Server(0);
    ServletContextHandler context = new ServletContextHandler("/");
    context.addServlet(new ServletHolder(new FakeBiBus()), "/bi/v1/disp");
    server.setHandler(context);
    server.start();
    url =
        "http://localhost:"
            + ((ServerConnector) server.getConnectors()[0]).getLocalPort()
            + "/bi/v1/disp";
  }

  @AfterEach
  void stopServer() throws Exception {
    server.stop();
  }

  private CognosSoapClient client(String password) throws HopException {
    return new CognosSoapClient(url, "LDAP", "hop", password, new LogChannel("test"));
  }

  @Test
  void aJobIsRunAndWaitedForInItsHistory() throws Exception {
    JobRun run;
    try (CognosSoapClient cognos = client(PASSWORD)) {
      cognos.logon();
      run = cognos.runJob(JOB, List.of(Map.entry("p_Year", "2027 & co")), true, 1, () -> false);
    }

    assertEquals(new JobRun("succeeded", List.of()), run);
    assertTrue(run.isSuccess());
    assertEquals(
        List.of(
            "contentManagerService/202004/ logon",
            "jobService/202004/.session run",
            "jobService/202004/.absolute wait",
            "contentManagerService/202004/ query",
            "contentManagerService/202004/ query",
            "contentManagerService/202004/ logoff"),
        calls);
    // The credentials, escaped twice: as XML text inside the XML of the message
    assertTrue(
        bodies.get("logon").contains("&lt;password&gt;s&amp;amp;cr&amp;lt;t&lt;/password&gt;"),
        bodies::toString);
    assertTrue(bodies.get("run").contains(JOB.replace("'", "&apos;")), bodies::toString);
    assertTrue(bodies.get("run").contains("<use xsi:type=\"xs:string\">2027 &amp; co</use>"));
    // The request of the conversation sent back as it came, its prefixes still declared
    assertTrue(bodies.get("wait").contains("conversation-state"), bodies::toString);
    assertTrue(bodies.get("query").contains(JOB.replace("'", "&apos;") + "/history"));
  }

  @Test
  void aFailedJobTellsTheErrorsOfItsHistory() throws Exception {
    historyStatuses = new ArrayList<>(List.of("failed"));
    JobRun run;
    try (CognosSoapClient cognos = client(PASSWORD)) {
      cognos.logon();
      run = cognos.runJob(JOB, List.of(), true, 1, () -> false);
    }

    assertFalse(run.isSuccess());
    assertEquals("failed", run.status());
    // The details of severity error only, not the information
    assertEquals(
        List.of("RSV-SRV-0040 Step 'Orders' failed: the prompt p_Year has no value"),
        run.messages());
  }

  @Test
  void aJobNotWaitedForIsSubmitted() throws Exception {
    JobRun run;
    try (CognosSoapClient cognos = client(PASSWORD)) {
      cognos.logon();
      run = cognos.runJob("i0E130B9A0A21463582535CF2D47B45F8", List.of(), false, 1, () -> false);
    }

    assertEquals(JobRun.SUBMITTED, run.status());
    assertTrue(run.isSuccess());
    assertFalse(calls.stream().anyMatch(call -> call.endsWith(" query")), calls::toString);
    // A store ID is given as the search path of the object
    assertTrue(
        bodies.get("run").contains("storeID(&quot;i0E130B9A0A21463582535CF2D47B45F8&quot;)"),
        bodies::toString);
  }

  @Test
  void aStoppedWaitCancelsTheJob() throws Exception {
    JobRun run;
    try (CognosSoapClient cognos = client(PASSWORD)) {
      cognos.logon();
      run = cognos.runJob(JOB, List.of(), true, 1, () -> true);
    }

    assertEquals(JobRun.STOPPED, run.status());
    assertTrue(calls.contains("jobService/202004/.control cancel"), calls::toString);
  }

  @Test
  void aRefusedLogonTellsTheMessageOfTheServer() throws Exception {
    try (CognosSoapClient cognos = client("wrong")) {
      HopException e = assertThrows(HopException.class, cognos::logon);
      assertTrue(e.getMessage().contains("CAM-AAA-0036 Unable to authenticate"), e.getMessage());
    }
    // Not logged on: no logoff
    assertEquals(List.of("contentManagerService/202004/ logon"), calls);
  }

  @Test
  void theJobsAreListedByTheirPath() throws Exception {
    List<JobEntry> jobs;
    try (CognosSoapClient cognos = client(PASSWORD)) {
      cognos.logon();
      jobs = cognos.listJobs();
    }

    assertEquals(
        List.of(
            new JobEntry(
                "Team Content/Finance/Monthly",
                "/content/folder[@name='Finance']/jobDefinition[@name='Monthly']"),
            new JobEntry("Team Content/Sales/Nightly", JOB)),
        jobs);
    assertTrue(bodies.get("query").contains(">//jobDefinition<"), bodies::toString);
  }

  @Test
  void theReportsAndTheirViewsAreListedInOneQueryEach() throws Exception {
    List<ReportEntry> reports;
    try (CognosSoapClient cognos = client(PASSWORD)) {
      cognos.logon();
      reports = cognos.listReports();
    }

    assertEquals(
        // The folders of the user last
        List.of(
            new ReportEntry(
                "Team Content/Sales/Orders",
                "/content/folder[@name='Sales']/report[@name='Orders']",
                false),
            new ReportEntry(
                "Team Content/Sales/Orders",
                "/content/folder[@name='Sales']/reportView[@name='Orders']",
                true),
            new ReportEntry(
                "~/My Folders/Mine",
                "CAMID(\"LDAP:u:hop\")/folder[@name='My Folders']/report[@name='Mine']",
                false)),
        reports);
    assertEquals(
        List.of(
            "contentManagerService/202004/ logon",
            "contentManagerService/202004/ query",
            "contentManagerService/202004/ query",
            "contentManagerService/202004/ logoff"),
        calls);
  }

  @Test
  void aReportIsFoundByItsPathToo() {
    assertEquals(
        "/content/*[@name='Sales']/*[@name='Orders']",
        CognosSoapClient.searchPathOf("Team Content/Sales/Orders"));
    // The root in the language of the server, an apostrophe in a name
    assertEquals(
        "/content/*[@name=\"Rapports d'activité\"]/*[@name='Ventes']",
        CognosSoapClient.searchPathOf("Contenu de l'équipe/Rapports d'activité/Ventes"));
    assertEquals(
        "~/folder[@name='My Folders']/*[@name='Mine']", CognosSoapClient.searchPathOf("~/Mine"));
    assertEquals(
        "/content/report[@name='Orders']",
        CognosSoapClient.searchPathOf(" /content/report[@name='Orders'] "));
    assertEquals(
        "storeID(\"i0E130B9A0A21463582535CF2D47B45F8\")",
        CognosSoapClient.searchPathOf("i0E130B9A0A21463582535CF2D47B45F8"));
  }

  @Test
  void aReportIsShownByThePathOfThePortal() {
    assertEquals(
        "Team Content/Sales/Orders",
        CognosSoapClient.labelOf("/content/folder[@name='Sales']/report[@name='Orders']"));
    // A slash or a bracket in a name, an apostrophe doubled
    assertEquals(
        "Team Content/A/B [1]/l'été",
        CognosSoapClient.labelOf("/content/folder[@name='A/B [1]']/report[@name='l''été']"));
    // A name with an apostrophe between double quotes, as the server gives it
    assertEquals(
        "Team Content/Facturation/Rapports/Contrôle des suppléments d'honoraires",
        CognosSoapClient.labelOf(
            "/content/folder[@name='Facturation']/folder[@name='Rapports']"
                + "/report[@name=\"Contrôle des suppléments d'honoraires\"]"));
    assertEquals(
        "~/My Folders/Mine",
        CognosSoapClient.labelOf(
            "CAMID(\"LDAP:u:o/hop\")/folder[@name='My Folders']/report[@name='Mine']"));
  }

  @Test
  void theStepsOfAJobAreListedWithThoseOfTheJobsItRuns() throws Exception {
    List<String> steps;
    try (CognosSoapClient cognos = client(PASSWORD)) {
      cognos.logon();
      steps = cognos.listJobSteps(JOB);
    }

    assertEquals(
        List.of(
            "/content/report[@name='Orders']",
            "/content/report[@name='Stock']",
            "/content/agentDefinition[@name='Alert']"),
        steps);
  }

  /** Answers as the dispatcher, in the RPC encoded style of the WSDL. */
  private class FakeBiBus extends HttpServlet {

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response)
        throws IOException {
      String body = new String(request.getInputStream().readAllBytes(), UTF_8);
      Document document;
      try {
        document = XmlHandler.loadXmlString(body, true, false);
      } catch (Exception e) {
        throw new IOException(e);
      }
      Element operation = firstElement(document.getElementsByTagNameNS("*", "Body").item(0));
      String name = operation.getLocalName();
      String action =
          request
              .getHeader("SOAPAction")
              .replace("\"", "")
              .replace("http://www.ibm.com/xmlns/prod/cognos/", "");
      calls.add(action + " " + name);
      bodies.put(name, body);
      response.setContentType("text/xml; charset=utf-8");
      if (name.equals("logon")) {
        logon(document, response);
      } else if (!body.contains("<id xsi:type=\"xs:string\">" + PASSPORT + "</id>")) {
        fault(response, "CAM-AAA-0022 No passport");
      } else {
        switch (name) {
          case "run", "wait" -> asynchReply(response, name.equals("wait"));
          case "cancel" -> envelope(response, "", "<ns1:cancelResponse/>");
          case "query" -> query(body, response);
          default -> envelope(response, "", "<ns1:" + name + "Response/>");
        }
      }
    }

    private void logon(Document document, HttpServletResponse response) throws IOException {
      String credentials = document.getElementsByTagName("credentials").item(0).getTextContent();
      if (!credentials.contains("<password>" + PASSWORD.replace("&", "&amp;").replace("<", "&lt;"))
          || !credentials.contains("<namespace>LDAP</namespace>")) {
        fault(response, "CAM-AAA-0036 Unable to authenticate: the credentials are not valid");
        return;
      }
      envelope(
          response,
          "<bus:biBusHeader xsi:type=\"bus:biBusHeader\"><bus:CAM xsi:type=\"bus:CAM\">"
              + "<CAMPassport xsi:type=\"bus:CAMPassport\"><id xsi:type=\"xs:string\">"
              + PASSPORT
              + "</id></CAMPassport></bus:CAM></bus:biBusHeader>",
          "<ns1:logonResponse/>");
    }

    /** Working first, with the request to wait for, then complete with the event of the run. */
    private void asynchReply(HttpServletResponse response, boolean isWait) throws IOException {
      if (isWait) {
        workingReplies--;
      }
      String status =
          workingReplies <= 0 ? "conversationComplete" : isWait ? "stillWorking" : "working";
      envelope(
          response,
          "",
          "<ns1:runResponse><result xsi:type=\"bus:asynchReply\">"
              + "<details xsi:type=\"SOAP-ENC:Array\" SOAP-ENC:arrayType=\"bus:asynchDetail[1]\">"
              + "<item xsi:type=\"bus:asynchDetailEventID\"><eventID xsi:type=\"xs:string\">"
              + "event-7</eventID></item></details>"
              + "<primaryRequest xsi:type=\"bus:asynchRequest\"><stateData"
              + " xsi:type=\"bus:xmlEncodedXML\">conversation-state</stateData></primaryRequest>"
              + "<status xsi:type=\"bus:asynchReplyStatusEnum\">"
              + status
              + "</status></result></ns1:runResponse>");
    }

    private void query(String body, HttpServletResponse response) throws IOException {
      String items;
      if (body.contains(">//report<")) {
        items =
            report("/content/folder[@name='Sales']/report[@name='Orders']")
                + report("CAMID(\"LDAP:u:hop\")/folder[@name='My Folders']/report[@name='Mine']");
      } else if (body.contains(">//reportView<")) {
        items = report("/content/folder[@name='Sales']/reportView[@name='Orders']");
      } else if (body.contains(">//jobDefinition<")) {
        items =
            job("Nightly", JOB)
                + job("Monthly", "/content/folder[@name='Finance']/jobDefinition[@name='Monthly']");
      } else if (body.contains(SUB_JOB.replace("'", "&apos;") + "/jobStepDefinition<")) {
        // The steps of the job run by a step: a report already run by the job, and another
        items = step("/content/report[@name='Orders']") + step("/content/report[@name='Stock']");
      } else if (body.contains("/jobStepDefinition<")) {
        items =
            step("/content/report[@name='Orders']")
                + step(SUB_JOB)
                + step("/content/agentDefinition[@name='Alert']");
      } else if (body.contains("//historyDetail")) {
        items =
            detail("Job started", "information")
                + detail(
                    "RSV-SRV-0040 Step 'Orders' failed: the prompt p_Year has no value", "error");
      } else {
        String status =
            historyStatuses.size() > 1 ? historyStatuses.removeFirst() : historyStatuses.getFirst();
        items =
            history("event-6", "succeeded", "2027-01-01T08:00:00")
                + history("event-7", status, "2027-01-02T08:00:00");
      }
      envelope(
          response,
          "",
          "<ns1:queryResponse><result xsi:type=\"SOAP-ENC:Array\">"
              + items
              + "</result></ns1:queryResponse>");
    }

    private String report(String searchPath) {
      return "<item xsi:type=\"bus:report\">" + prop("searchPath", searchPath) + "</item>";
    }

    private String job(String name, String searchPath) {
      return "<item xsi:type=\"bus:jobDefinition\">"
          + prop("searchPath", searchPath)
          + prop("defaultName", name)
          + "</item>";
    }

    /** A step, its object referenced as the server gives it: by its search path only. */
    private String step(String searchPath) {
      return "<item xsi:type=\"bus:jobStepDefinition\"><stepObject"
          + " xsi:type=\"bus:baseClassArrayProp\"><value xsi:type=\"SOAP-ENC:Array\">"
          + "<item xsi:type=\"bus:"
          + (searchPath.contains("jobDefinition") ? "jobDefinition" : "report")
          + "\">"
          + prop("searchPath", searchPath)
          + "</item></value></stepObject></item>";
    }

    private String history(String event, String status, String time) {
      return "<item xsi:type=\"bus:history\">"
          + prop("searchPath", JOB + "/history[@eventID='" + event + "']")
          + prop("eventID", event)
          + prop("status", status)
          + prop("requestedExecutionTime", time)
          + "</item>";
    }

    private String detail(String text, String severity) {
      return "<item xsi:type=\"bus:historyDetail\">"
          + prop("detail", text)
          + prop("severity", severity)
          + "</item>";
    }

    private String prop(String name, String value) {
      return "<"
          + name
          + " xsi:type=\"bus:stringProp\"><value xsi:type=\"xs:string\">"
          + value.replace("&", "&amp;").replace("<", "&lt;").replace("'", "&apos;")
          + "</value></"
          + name
          + ">";
    }

    private void fault(HttpServletResponse response, String message) throws IOException {
      response.setStatus(500);
      envelope(
          response,
          "",
          "<SOAP-ENV:Fault><faultcode>SOAP-ENV:Client</faultcode><faultstring>Client Error"
              + "</faultstring><detail><bus:exception><bus:message><bus:messageString>"
              + message
              + "</bus:messageString></bus:message></bus:exception></detail></SOAP-ENV:Fault>");
    }

    /** An envelope declaring the prefixes its body uses, as the server does, on its root only. */
    private void envelope(HttpServletResponse response, String header, String body)
        throws IOException {
      String xml =
          "<SOAP-ENV:Envelope xmlns:SOAP-ENV=\"http://schemas.xmlsoap.org/soap/envelope/\""
              + " xmlns:SOAP-ENC=\"http://schemas.xmlsoap.org/soap/encoding/\""
              + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\""
              + " xmlns:xs=\"http://www.w3.org/2001/XMLSchema\""
              + " xmlns:bus=\"http://developer.cognos.com/schemas/bibus/3/\""
              + " xmlns:ns1=\"http://developer.cognos.com/schemas/jobService/1\">"
              + (header.isEmpty() ? "" : "<SOAP-ENV:Header>" + header + "</SOAP-ENV:Header>")
              + "<SOAP-ENV:Body>"
              + body
              + "</SOAP-ENV:Body></SOAP-ENV:Envelope>";
      response.getOutputStream().write(xml.getBytes(UTF_8));
    }

    private Element firstElement(Node parent) {
      for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
        if (node instanceof Element element) {
          return element;
        }
      }
      throw new IllegalStateException("No operation in the body");
    }
  }
}
