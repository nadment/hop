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

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.hop.cognos.CognosClient.Source;
import org.apache.hop.cognos.CognosClient.SourceType;
import org.apache.hop.core.Const;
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
import org.w3c.dom.NodeList;

/** Calls a fake Mashup Service answering as the CMS guide documents its REST interface. */
class CognosClientTest {

  private static final String PASSWORD = "s&cr<t";

  private static final String PASSPORT = "passport-1";

  private static final byte[] OUTPUT = "%PDF-1.7 report".getBytes(UTF_8);

  private Server server;

  private String url;

  /** The requests received: {@code METHOD path?query}. */
  private final List<String> calls = new ArrayList<>();

  /** The credentials of the last logon, by name. */
  private final Map<String, String> credentials = new HashMap<>();

  /** How many times the server answers 202 before the output. */
  private int pendingPolls = 2;

  /** Whether the server allows an anonymous access. */
  private boolean anonymous;

  @BeforeAll
  static void initHop() throws HopException {
    HopClientEnvironment.init();
  }

  @BeforeEach
  void startServer() throws Exception {
    server = new Server(0);
    ServletContextHandler context = new ServletContextHandler("/");
    context.addServlet(new ServletHolder(new FakeMashupService()), "/bi/v1/disp/rds/*");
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

  private CognosClient client(String username, String password) throws HopException {
    return new CognosClient(url, "LDAP", username, password, new LogChannel("test"));
  }

  @Test
  void aReportIsRunWithItsPromptsAndPolledUntilItsOutput() throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (CognosClient cognos = client("hop", PASSWORD)) {
      cognos.logon();
      assertTrue(
          cognos.runReport(
              "Public Folders/Sales/Orders 2024",
              "PDF",
              List.of(Map.entry("Year", "2024"), Map.entry("Country", "France & co")),
              false,
              out,
              1,
              () -> false));
    }

    assertEquals("LDAP", credentials.get("CAMNamespace"));
    assertEquals("hop", credentials.get("CAMUsername"));
    assertEquals(PASSWORD, credentials.get("CAMPassword"));
    assertEquals(new String(OUTPUT, UTF_8), out.toString(UTF_8));
    assertEquals(
        List.of(
            "POST /auth/logon",
            "GET /outputFormat/path/Public%20Folders/Sales/Orders%202024/PDF"
                + "?v=3&async=MANUAL&p_Year=2024&p_Country=France+%26+co",
            "GET /sessionOutput/conversationID/c1?v=3",
            "GET /sessionOutput/conversationID/c1?v=3",
            "GET /auth/logoff"),
        calls);
  }

  @Test
  void theOutputIsSavedInTheContentStoreOnRequest() throws Exception {
    pendingPolls = 0;
    try (CognosClient cognos = client("hop", PASSWORD)) {
      cognos.logon();
      cognos.runReport(
          "i0E130B9A0A21463582535CF2D47B45F8",
          "CSV",
          List.of(),
          true,
          new ByteArrayOutputStream(),
          1,
          () -> false);
    }

    assertEquals(
        "GET /outputFormat/report/i0E130B9A0A21463582535CF2D47B45F8/CSV"
            + "?v=3&async=MANUAL&saveOutput=true",
        calls.get(1));
  }

  @Test
  void aWrongPasswordIsRefusedWithWhatTheServerAsks() {
    HopException e =
        assertThrows(
            HopException.class,
            () -> {
              try (CognosClient cognos = client("hop", "wrong")) {
                cognos.logon();
              }
            });

    assertTrue(e.getMessage().contains("CAMPassword"), e.getMessage());
    // Not logged on: no logoff
    assertEquals(List.of("POST /auth/logon"), calls);
  }

  @Test
  void anAnonymousAccessSendsEmptyCredentials() throws Exception {
    assertThrows(HopException.class, () -> client("", "").logon());
    assertTrue(credentials.isEmpty());

    anonymous = true;
    try (CognosClient cognos = client("", "")) {
      cognos.logon();
    }
    assertTrue(credentials.isEmpty());
  }

  @Test
  void theOutputFormatsOfAReportAreListed() throws Exception {
    try (CognosClient cognos = client("hop", PASSWORD)) {
      cognos.logon();
      assertEquals(
          List.of("CSV", "PDF", "spreadsheetML"),
          cognos.getOutputFormats("/content/folder[@name='Sales']/report[@name='Orders']"));
    }

    assertEquals(
        "GET /outputFormats/searchPath/content/folder%5B%40name%3D%27Sales%27%5D"
            + "/report%5B%40name%3D%27Orders%27%5D?v=3",
        calls.get(1));
  }

  @Test
  void anErrorOfTheServerIsReportedWithItsMessage() throws Exception {
    try (CognosClient cognos = client("hop", PASSWORD)) {
      cognos.logon();
      HopException e =
          assertThrows(
              HopException.class,
              () ->
                  cognos.runReport(
                      "Public Folders/Missing",
                      "PDF",
                      List.of(),
                      false,
                      new ByteArrayOutputStream(),
                      1,
                      () -> false));
      assertTrue(e.getMessage().contains("RSV-CM-0005 Report not found"), e.getMessage());
      assertTrue(e.getMessage().contains("500"), e.getMessage());
    }
  }

  @Test
  void theCallsWithoutLogonAreRefused() throws Exception {
    try (CognosClient cognos = client("hop", PASSWORD)) {
      HopException e =
          assertThrows(
              HopException.class,
              () ->
                  cognos.runReport(
                      "Public Folders/Sales/Orders",
                      "PDF",
                      List.of(),
                      false,
                      new ByteArrayOutputStream(),
                      1,
                      () -> false));
      assertTrue(e.getMessage().contains("403"), e.getMessage());
    }
  }

  @Test
  void theWaitStopsWhenAsked() throws Exception {
    pendingPolls = 100;
    try (CognosClient cognos = client("hop", PASSWORD)) {
      cognos.logon();
      assertFalse(
          cognos.runReport(
              "i0E130B9A0A21463582535CF2D47B45F8",
              "PDF",
              List.of(),
              false,
              new ByteArrayOutputStream(),
              1,
              () -> true));
    }
    // The logon, the report answered 202, the logoff: the polling URL is never called
    assertEquals(3, calls.size());
  }

  @Test
  void anAnswerIsReadInItsCharset() {
    String message =
        "DPR-ERR-2109 Le répartiteur ne peut pas répondre à cette demande actuellement."
            + " Il est en cours d’initialisation.";
    // An error page of the dispatcher in French: no charset told, written for Windows
    assertEquals(
        message,
        CognosClient.decode(
            message.getBytes(Charset.forName("windows-1252")), headers("text/html")));
    assertEquals(
        message,
        CognosClient.decode(
            message.getBytes(Charset.forName("windows-1252")), headers("text/xml; charset=UTF-8")));
    assertEquals(
        message, CognosClient.decode(message.getBytes(UTF_8), headers("text/xml; charset=utf-8")));
    assertEquals(message, CognosClient.decode(message.getBytes(UTF_8), headers("text/xml")));
    assertEquals(
        message,
        CognosClient.decode(
                message.replace('’', '\'').getBytes(ISO_8859_1),
                headers("text/html; charset=\"ISO-8859-1\""))
            .replace('\'', '’'));
  }

  private static HttpHeaders headers(String contentType) {
    return HttpHeaders.of(Map.of("Content-Type", List.of(contentType)), (name, value) -> true);
  }

  @Test
  void thePromptsOfAReportAreListed() throws Exception {
    try (CognosClient cognos = client("hop", PASSWORD)) {
      cognos.logon();
      // Each parameter once, in the order of the page; the sign-on of a data source left out
      assertEquals(
          List.of("P_Year", "P_Date", "P_Title"),
          cognos.getPromptNames("Team Content/Sales/Orders"));
      HopException e =
          assertThrows(HopException.class, () -> cognos.getPromptNames("Team Content/Missing"));
      assertTrue(e.getMessage().contains("Report not found"), e.getMessage());
    }
    assertTrue(
        calls.contains("GET /reportPrompts/path/Team%20Content/Sales/Orders?v=3"), calls::toString);
  }

  @Test
  void thePromptsOfSeveralReportsAreListedOnceSkippingTheOnesThatCantBeRead() throws Exception {
    try (CognosClient cognos = client("hop", PASSWORD)) {
      cognos.logon();
      // As the steps of a job: a report twice, an object without prompt page
      assertEquals(
          List.of("P_Year", "P_Date", "P_Title"),
          cognos.getPromptNames(
              List.of(
                  "Team Content/Sales/Orders",
                  "Team Content/Missing",
                  "Team Content/Sales/Orders")));
      // Nothing can be read: the error is told
      HopException e =
          assertThrows(
              HopException.class, () -> cognos.getPromptNames(List.of("Team Content/Missing")));
      assertTrue(e.getMessage().contains("Report not found"), e.getMessage());
      assertEquals(List.of(), cognos.getPromptNames(List.of()));

      // Each report told before it is read, with the progress, the one that can't be read too
      List<String> told = new ArrayList<>();
      cognos.getPromptNames(
          List.of("Team Content/Sales/Orders", "Team Content/Missing"),
          (report, read, total) -> told.add(read + "/" + total + " " + report));
      assertEquals(List.of("0/2 Team Content/Sales/Orders", "1/2 Team Content/Missing"), told);
    }
  }

  @Test
  void anAnswerGivenLaterIsFollowed() throws Exception {
    try (CognosClient cognos = client("hop", PASSWORD)) {
      cognos.logon();
      assertEquals(
          List.of("CSV", "PDF", "spreadsheetML"),
          cognos.getOutputFormats("Team Content/Sales/Later"));
    }
    assertTrue(
        calls.contains("GET /outputFormats/path/Team%20Content/Sales/Later?v=3"), calls::toString);
    // The answer is read where the receipt of the server points to
    assertTrue(calls.contains("GET /sessionOutput/conversationID/formats?v=3"), calls::toString);
  }

  @Test
  void aReportIsIdentifiedByItsText() {
    assertEquals(SourceType.PATH, Source.of("Public Folders/Sales").type());
    assertEquals(SourceType.PATH, Source.of("~/My report").type());
    assertEquals(SourceType.SEARCH_PATH, Source.of("/content/folder[@name='A']").type());
    assertEquals(SourceType.SEARCH_PATH, Source.of("CAMID(\"LDAP:u:hop\")/folder").type());
    assertEquals(SourceType.REPORT, Source.of(" i0E130B9A0A21463582535CF2D47B45F8 ").type());
    assertEquals(SourceType.PATH, Source.of("i0E13").type());
  }

  @Test
  void aSlashBetweenQuotesIsPartOfAName() {
    assertEquals(
        "content/report%5B%40name%3D%27A%2FB%27%5D",
        CognosClient.encodePath("content/report[@name='A/B']", true));
  }

  @Test
  void anApostropheInAPathIsALetter() {
    // A root named in the language of the server, with an apostrophe, sent as it is
    assertEquals(
        "path/Contenu%20de%20l%27%C3%A9quipe/Activit%C3%A9/Liste%20des%20naissances",
        Source.of("Contenu de l'équipe/Activité/Liste des naissances").toUrlPart());
  }

  @Test
  void anInvalidUrlIsRefused() {
    assertThrows(HopException.class, () -> new CognosClient("cognos:9300", "", "", "", null));
  }

  @Test
  void theMessageOfAnXmlAnswerIsItsFaultString() {
    assertEquals(
        "Bad request",
        CognosClient.message(
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><s:Fault>"
                + "<faultstring>Bad request</faultstring></s:Fault></s:Body></s:Envelope>"));
    assertEquals("Not XML", CognosClient.message("  Not\n XML "));
  }

  @Test
  void theCauseOfAFailedReportIsTakenFromTheTrace() {
    // As Cognos Analytics 12 answers a report run with a date prompt in a wrong format
    String item = "&lt;ns1:message xsi:type=\"bus:message\"&gt;&lt;ns1:messageString xsi:type=";
    String end = "&lt;/ns1:messageString&gt;&lt;/ns1:message&gt;\n";
    String body =
        "<rds:error xmlns:rds=\"http://www.ibm.com/xmlns/prod/cognos/rds/types/201310\">"
            + "<rds:message>RDS-ERR-1018 Report failed.</rds:message><rds:trace>AxisFault\n"
            + " faultString: Client Error\n"
            + item
            + "\"xs:string\"&gt;QFS-ERR-0139 The request has several errors."
            + end
            + item
            + "\"xs:string\"&gt;QE-DEF-0381 The format of prompt 'p_period' is not valid."
            + end
            + item
            + "\"xs:string\"&gt;RSV-SRV-0042 Trace back:"
            + end
            + item
            + "\"xs:string\"&gt;RSReportService.cpp(734): QFException: CCL_CAUGHT"
            + end
            + "Client Error\n    at org.apache.axis.message.SOAPFaultBuilder.createFault"
            + "</rds:trace></rds:error>";

    assertEquals(
        String.join(
            Const.CR,
            "RDS-ERR-1018 Report failed.",
            "QFS-ERR-0139 The request has several errors.",
            "QE-DEF-0381 The format of prompt 'p_period' is not valid."),
        CognosClient.message(body));
  }

  /** Answers as the REST interface of the Mashup Service, under {@code /bi/v1/disp/rds}. */
  private class FakeMashupService extends HttpServlet {

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response)
        throws IOException {
      String path = request.getPathInfo();
      String query = request.getQueryString();
      // The URI as sent, not decoded, to check its encoding
      String rawPath = request.getRequestURI().substring("/bi/v1/disp/rds".length());
      calls.add(request.getMethod() + " " + rawPath + (query == null ? "" : "?" + query));
      response.setCharacterEncoding("UTF-8");
      if (path.equals("/auth/logon")) {
        logon(request, response);
      } else if (!isLoggedOn(request)) {
        response.sendError(403);
      } else if (path.equals("/auth/logoff")) {
        xml(
            response,
            "<rds:noerror xmlns:rds=\"http://developer.cognos.com/schemas/rds/types/2\"/>");
      } else if (path.startsWith("/outputFormats/") && path.endsWith("Later")) {
        // As Cognos Analytics 12: a receipt, its URL relative to the one called, no Location
        response.setStatus(303);
        String up = "../".repeat((int) path.chars().filter(c -> c == '/').count());
        xml(
            response,
            "<rds:receipt xmlns:rds=\"http://www.ibm.com/xmlns/prod/cognos/rds/types/201310\">"
                + "<rds:status>complete</rds:status><rds:url>"
                + up
                + "rds/sessionOutput/conversationID/formats?v=3</rds:url>"
                + "<rds:conversationID>formats</rds:conversationID></rds:receipt>");
      } else if (path.startsWith("/outputFormats/")
          || path.equals("/sessionOutput/conversationID/formats")) {
        xml(
            response,
            "<rds:GetOutputFormatsResponse xmlns:rds=\"http://developer.cognos.com/schemas/rds/"
                + "types/2\"><rds:supportedFormats><rds:outputFormatName>CSV</rds:outputFormatName>"
                + "<rds:outputFormatName>PDF</rds:outputFormatName>"
                + "<rds:outputFormatName>spreadsheetML</rds:outputFormatName>"
                + "</rds:supportedFormats></rds:GetOutputFormatsResponse>");
      } else if (path.startsWith("/reportPrompts/") && path.endsWith("Orders")) {
        // A prompt page in LDX format, as the CMS guide shows it: a parameter the layout only
        // uses is a control too
        xml(
            response,
            "<document xmlns=\"http://www.ibm.com/xmlns/prod/cognos/layoutData/200904\"><pages>"
                + "<page><body><item><blk><item><p_value><id>_P1</id><pname>P_Year</pname>"
                + "<selOptions><sval><use>2024</use><disp>2024</disp></sval></selOptions>"
                + "</p_value></item><item><p_date><pname>P_Date</pname><req>true</req></p_date>"
                + "</item><item><p_dsrc><pname>Warehouse</pname></p_dsrc></item><item><p_value>"
                + "<pname>P_Year</pname></p_value></item><item><p_text><pname>P_Title</pname>"
                + "</p_text></item></blk></item></body></page></pages></document>");
      } else if (path.contains("Missing")) {
        response.setStatus(500);
        xml(
            response,
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><s:Fault>"
                + "<faultcode>s:Server</faultcode><faultstring>RSV-CM-0005 Report not found"
                + "</faultstring></s:Fault></s:Body></s:Envelope>");
      } else if (pendingPolls > 0) {
        pendingPolls--;
        response.setStatus(202);
        response.setHeader("Location", "/bi/v1/disp/rds/sessionOutput/conversationID/c1?v=3");
      } else {
        response.setContentType("application/pdf");
        response.getOutputStream().write(OUTPUT);
      }
    }

    private boolean isLoggedOn(HttpServletRequest request) {
      if (anonymous) {
        return true;
      }
      if (request.getCookies() != null) {
        for (Cookie cookie : request.getCookies()) {
          if (cookie.getName().equals("cam_passport") && cookie.getValue().equals(PASSPORT)) {
            return true;
          }
        }
      }
      return false;
    }

    private void logon(HttpServletRequest request, HttpServletResponse response)
        throws IOException {
      credentials.clear();
      try {
        Document document = XmlHandler.loadXmlString(request.getParameter("xmlData"));
        NodeList elements = document.getElementsByTagName("credentialElements");
        for (int i = 0; i < elements.getLength(); i++) {
          Element element = (Element) elements.item(i);
          credentials.put(
              element.getElementsByTagName("name").item(0).getTextContent(),
              element.getElementsByTagName("actualValue").item(0).getTextContent());
        }
      } catch (Exception e) {
        throw new IOException(e);
      }
      boolean accepted =
          credentials.isEmpty()
              ? anonymous
              : "hop".equals(credentials.get("CAMUsername"))
                  && PASSWORD.equals(credentials.get("CAMPassword"));
      if (accepted) {
        Cookie passport = new Cookie("cam_passport", PASSPORT);
        passport.setPath("/");
        response.addCookie(passport);
        xml(
            response,
            "<auth:accountInfo xmlns:auth=\"http://developer.cognos.com/schemas/ccs/auth/types/1\">"
                + "<auth:accountID>CAMID(\"LDAP:u:hop\")</auth:accountID>"
                + "<auth:displayName>hop</auth:displayName></auth:accountInfo>");
      } else {
        xml(
            response,
            "<auth:credentialPrompt"
                + " xmlns:auth=\"http://developer.cognos.com/schemas/ccs/auth/types/1\">"
                + "<auth:credentialElements><auth:name>CAMUsername</auth:name><auth:value>"
                + "<auth:actualValue>hop</auth:actualValue></auth:value></auth:credentialElements>"
                + "<auth:credentialElements><auth:name>CAMPassword</auth:name><auth:value>"
                + "<auth:missingValue/></auth:value></auth:credentialElements>"
                + "</auth:credentialPrompt>");
      }
    }

    private void xml(HttpServletResponse response, String body) throws IOException {
      response.setContentType("text/xml");
      response.getOutputStream().write(body.getBytes(UTF_8));
    }
  }
}
