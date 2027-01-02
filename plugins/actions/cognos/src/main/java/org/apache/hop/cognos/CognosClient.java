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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.apache.hop.core.Const;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.exception.HopXmlException;
import org.apache.hop.core.logging.ILogChannel;
import org.apache.hop.core.xml.XmlHandler;
import org.apache.hop.i18n.BaseMessages;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Calls the REST interface of the IBM Cognos Mashup Service (CMS) of a Cognos Analytics server:
 * logs on with a namespace, a user and a password, runs a report and downloads its output in one of
 * the formats of Cognos Viewer, such as PDF, CSV or Excel.
 *
 * <p>The URL is the one of the dispatcher or of the gateway, ending with {@code /bi/v1/disp}: the
 * resources are under {@code <url>/rds}. The logon sets the session cookies, kept by the client for
 * the next calls. A report is run asynchronously ({@code async=MANUAL}): the server answers HTTP
 * 202 with a polling URL in the {@code Location} header, followed until the output comes.
 *
 * <pre>{@code
 * try (CognosClient cognos = new CognosClient(url, "LDAP", "hop", password, log)) {
 *   cognos.logon();
 *   cognos.runReport("Public Folders/Sales/Orders", "PDF", prompts, false, out, 2000, () -> false);
 * }
 * }</pre>
 */
public final class CognosClient implements AutoCloseable {

  private static final Class<?> PKG = CognosClient.class;

  /** The version of the REST interface asked for, as in the examples of the CMS guide. */
  private static final String VERSION = "3";

  /** A store ID: {@code i} then 32 hexadecimal digits. */
  static final Pattern STORE_ID = Pattern.compile("i\\p{XDigit}{32}");

  /** A message quoted in the trace of an error: {@code <ns1:messageString ...>text</...>}. */
  private static final Pattern TRACE_MESSAGE =
      Pattern.compile("<(?:\\w+:)?messageString\\b[^>]*>([^<]*)<");

  /** The code that starts a message of Cognos, such as {@code QE-DEF-0381}. */
  private static final Pattern COGNOS_CODE = Pattern.compile("[A-Z]{2,4}-[A-Z]{2,4}-\\d{4}\\b");

  /** The message that only announces the call stack of the server. */
  private static final String TRACEBACK_CODE = "RSV-SRV-0042";

  /** The longest part of an answer quoted in an error. */
  private static final int MAX_QUOTED = 500;

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);

  /** How long to wait between two polls of an answer that isn't ready, as prompts or formats. */
  private static final long POLLING_MILLIS = 500;

  /** How many times to follow or poll an answer before giving up: about a minute. */
  private static final int MAX_POLLS = 120;

  /** How the CMS identifies a report: its source type. */
  public enum SourceType {
    /** A simplified path, such as {@code Public Folders/Sales/Orders}. */
    PATH("path"),
    /** A search path, such as {@code /content/folder[@name='Sales']/report[@name='Orders']}. */
    SEARCH_PATH("searchPath"),
    /** A store ID, such as {@code i0E130B9A0A21463582535CF2D47B45F8}. */
    REPORT("report");

    private final String code;

    SourceType(String code) {
      this.code = code;
    }

    /**
     * @return the source type in the URL of the CMS
     */
    public String getCode() {
      return code;
    }
  }

  /**
   * A report, as the CMS identifies it.
   *
   * @param type its source type
   * @param id its path, search path or store ID
   */
  public record Source(SourceType type, String id) {

    /**
     * Tells how an object of the Content Store is identified from its text: a search path starts
     * with {@code /}, {@code CAMID(} or {@code storeID(}, a store ID is {@code i} then 32
     * hexadecimal digits, anything else is a path. The REST and the SOAP clients both go by it.
     *
     * @param report the path, the search path or the store ID of the report
     * @return the report
     */
    public static Source of(String report) {
      String text = report.trim();
      if (STORE_ID.matcher(text).matches()) {
        return new Source(SourceType.REPORT, text);
      }
      if (text.startsWith("/") || text.startsWith("CAMID(") || text.startsWith("storeID(")) {
        return new Source(SourceType.SEARCH_PATH, text);
      }
      return new Source(SourceType.PATH, text);
    }

    /**
     * @return the source type and the id, encoded for a URL: {@code path/Public%20Folders/Sales};
     *     the leading slash of a search path is dropped, as in the examples of the CMS guide
     */
    String toUrlPart() {
      String path = type == SourceType.SEARCH_PATH ? StringUtils.removeStart(id, "/") : id;
      return type.getCode() + "/" + encodePath(path, type == SourceType.SEARCH_PATH);
    }
  }

  /** An answer given later: 202, or a redirection to its receipt. */
  private static boolean isPending(int status) {
    return status == 202 || (status >= 300 && status < 400);
  }

  private final URI url;

  private final String namespace;

  private final String username;

  private final String password;

  private final ILogChannel log;

  private final HttpClient http;

  private boolean loggedOn;

  /**
   * Creates a client, not logged on yet.
   *
   * @param url the URL of the dispatcher or of the gateway, such as {@code
   *     http://cognos:9300/bi/v1/disp}
   * @param namespace the id of the authentication namespace, empty when the server has one only
   * @param username the user, empty for an anonymous access
   * @param password the password of the user
   * @param log logs the calls at the debug level
   * @throws HopException if the URL isn't valid
   */
  public CognosClient(
      String url, String namespace, String username, String password, ILogChannel log)
      throws HopException {
    this.url = toUri(url);
    this.namespace = StringUtils.trimToEmpty(namespace);
    this.username = StringUtils.trimToEmpty(username);
    this.password = StringUtils.defaultString(password);
    this.log = log;
    this.http = newHttpClient();
  }

  /**
   * @return a client keeping the cookies of the session, following no redirection itself: the
   *     server answers a receipt to follow with a redirection
   */
  static HttpClient newHttpClient() {
    return HttpClient.newBuilder()
        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(CONNECT_TIMEOUT)
        .build();
  }

  /**
   * @param url the URL of the dispatcher or of the gateway, as typed
   * @return the URL, without its trailing slash
   * @throws HopException if it isn't an HTTP or HTTPS URL with a host
   */
  static URI toUri(String url) throws HopException {
    String text = StringUtils.removeEnd(StringUtils.trimToEmpty(url), "/");
    try {
      URI uri = new URI(text);
      if (uri.getScheme() != null
          && uri.getScheme().toLowerCase().startsWith("http")
          && uri.getHost() != null) {
        return uri;
      }
    } catch (URISyntaxException e) {
      // Told below
    }
    throw new HopException(BaseMessages.getString(PKG, "CognosClient.Error.Url", url));
  }

  /**
   * Logs on with the namespace, the user and the password, through the {@code auth/logon} resource.
   * Without a user, empty credentials are sent: the server accepts them when it allows an anonymous
   * access, otherwise it answers what is missing.
   *
   * @throws HopException if the server can't be called or refuses the credentials
   */
  public void logon() throws HopException {
    StringBuilder credentials = new StringBuilder("<credentials>");
    if (!username.isEmpty()) {
      if (!namespace.isEmpty()) {
        appendCredential(credentials, "CAMNamespace", namespace);
      }
      appendCredential(credentials, "CAMUsername", username);
      appendCredential(credentials, "CAMPassword", password);
    }
    credentials.append("</credentials>");

    HttpRequest request =
        HttpRequest.newBuilder(resource("auth/logon"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "xmlData=" + URLEncoder.encode(credentials.toString(), UTF_8)))
            .build();
    Document answer = parse(getText(request, "auth/logon"));
    if (findElement(answer, "accountInfo") == null) {
      // The server asks again for what it is missing, or refuses the credentials
      List<String> missing = new ArrayList<>();
      NodeList elements = answer.getElementsByTagNameNS("*", "credentialElements");
      for (int i = 0; i < elements.getLength(); i++) {
        Element element = (Element) elements.item(i);
        if (findElement(element, "missingValue") != null) {
          missing.add(textOf(element, "name"));
        }
      }
      String asked = String.join(", ", missing);
      throw new HopException(
          username.isEmpty()
              ? BaseMessages.getString(PKG, "CognosClient.Error.Anonymous", url, asked)
              : BaseMessages.getString(PKG, "CognosClient.Error.Logon", username, url, asked));
    }
    loggedOn = true;
    log.logDebug(BaseMessages.getString(PKG, "CognosClient.Log.LoggedOn", username, url));
  }

  private static void appendCredential(StringBuilder xml, String name, String value) {
    xml.append("<credentialElements><name>")
        .append(name)
        .append("</name><value><actualValue>")
        .append(Const.escapeXml(value))
        .append("</actualValue></value></credentialElements>");
  }

  /**
   * Lists the output formats of a report, through the {@code outputFormats} resource.
   *
   * @param report the path, the search path or the store ID of the report
   * @return the formats, such as {@code PDF}, {@code CSV} or {@code spreadsheetML}
   * @throws HopException if the server can't be called or doesn't find the report
   */
  public List<String> getOutputFormats(String report) throws HopException {
    URI uri = resource("outputFormats/" + Source.of(report).toUrlPart() + "?v=" + VERSION);
    String answer = getFollowing(uri, "outputFormats");
    List<String> formats = new ArrayList<>();
    NodeList names = parse(answer).getElementsByTagNameNS("*", "outputFormatName");
    for (int i = 0; i < names.getLength(); i++) {
      formats.add(names.item(i).getTextContent().trim());
    }
    return formats;
  }

  /**
   * Lists the prompt parameters of several reports, such as the reports of the steps of a job, each
   * once. An object without prompt page, such as an agent, is skipped: only when none of them can
   * be read is the error told.
   *
   * @param reports the paths, search paths or store IDs of the reports
   * @return the names of the parameters, in the order of the reports then of their pages
   * @throws HopException if the server can't be called, or no report can be read
   */
  public List<String> getPromptNames(List<String> reports) throws HopException {
    return getPromptNames(reports, (report, read, total) -> {});
  }

  /** Told each report before its prompts are read, while the prompts of several are listed. */
  @FunctionalInterface
  public interface ReportListener {

    /**
     * @param report the report, as given
     * @param read how many reports are read already
     * @param total how many reports there are
     */
    void reading(String report, int read, int total);
  }

  /**
   * Lists the prompt parameters of several reports, as {@link #getPromptNames(List)}, telling each
   * report before it is read.
   *
   * @param reports the paths, search paths or store IDs of the reports
   * @param onReport told each report before it is read, with the progress of the listing
   * @return the names of the parameters, in the order of the reports then of their pages
   * @throws HopException if the server can't be called, or no report can be read
   */
  public List<String> getPromptNames(List<String> reports, ReportListener onReport)
      throws HopException {
    List<String> names = new ArrayList<>();
    HopException failure = null;
    boolean isRead = false;
    for (int i = 0; i < reports.size(); i++) {
      String report = reports.get(i);
      onReport.reading(report, i, reports.size());
      try {
        for (String name : getPromptNames(report)) {
          if (!names.contains(name)) {
            names.add(name);
          }
        }
        isRead = true;
      } catch (HopException e) {
        log.logDebug(e.getMessage());
        failure = failure == null ? e : failure;
      }
    }
    if (!isRead && failure != null) {
      throw failure;
    }
    return names;
  }

  /**
   * Lists the prompt parameters of a report, through the {@code reportPrompts} resource: the {@code
   * pname} of each prompt control of its prompt page, in LDX format, those the layout only uses
   * included. Only the first prompt page is read. The sign-on of a data source isn't a parameter,
   * it is left out.
   *
   * @param report the path, the search path or the store ID of the report
   * @return the names of the parameters, without the {@code p_} prefix, in the order of the page
   * @throws HopException if the server can't be called or doesn't find the report
   */
  public List<String> getPromptNames(String report) throws HopException {
    URI uri = resource("reportPrompts/" + Source.of(report).toUrlPart() + "?v=" + VERSION);
    String answer = getFollowing(uri, "reportPrompts");
    List<String> names = new ArrayList<>();
    NodeList controls = parse(answer).getElementsByTagNameNS("*", "pname");
    for (int i = 0; i < controls.getLength(); i++) {
      Node control = controls.item(i);
      String name = control.getTextContent().trim();
      boolean isSignOn =
          control.getParentNode() != null
              && "p_dsrc".equals(control.getParentNode().getLocalName());
      if (!name.isEmpty() && !isSignOn && !names.contains(name)) {
        names.add(name);
      }
    }
    return names;
  }

  /**
   * Runs a report through the {@code outputFormat} resource and writes its output, waiting for the
   * end of the report on the server.
   *
   * @param report the path, the search path or the store ID of the report
   * @param format the output format, such as {@code PDF}
   * @param prompts the values of the prompts of the report, sent as {@code p_<name>=<value>}: a
   *     range is {@code start:end}, see the CMS guide
   * @param saveOutput true to save a version of the output in the Content Store as well
   * @param out receives the output
   * @param pollingMillis how long to wait between two polls of a report still running
   * @param isStopped tells when to stop waiting
   * @return true when the output is written, false when stopped before
   * @throws HopException if the server can't be called, refuses the report or fails to run it
   * @throws InterruptedException if the thread is interrupted
   */
  public boolean runReport(
      String report,
      String format,
      List<Map.Entry<String, String>> prompts,
      boolean saveOutput,
      OutputStream out,
      long pollingMillis,
      BooleanSupplier isStopped)
      throws HopException, InterruptedException {
    URI uri = outputFormatUri(report, format, prompts, saveOutput);
    log.logDebug(BaseMessages.getString(PKG, "CognosClient.Log.Run", uri));
    while (true) {
      HttpResponse<InputStream> response =
          send(
              HttpRequest.newBuilder(uri).GET().build(),
              HttpResponse.BodyHandlers.ofInputStream(),
              report);
      int status = response.statusCode();
      if (status == 200) {
        try (InputStream body = response.body()) {
          body.transferTo(out);
        } catch (IOException e) {
          throw new HopException(
              BaseMessages.getString(PKG, "CognosClient.Error.Output", report), e);
        }
        return true;
      }
      String text = readText(response);
      if (!isPending(status)) {
        // The whole answer: the error may tell its cause beyond the message kept
        log.logDebug(BaseMessages.getString(PKG, "CognosClient.Log.Answer", report, status, text));
        throw httpError(report, status, text);
      }
      // Still running: poll the URL given by the server
      String location = locationOf(response.headers(), text);
      if (location == null) {
        throw new HopException(
            BaseMessages.getString(PKG, "CognosClient.Error.NoLocation", report, status));
      }
      uri = uri.resolve(location);
      log.logDebug(BaseMessages.getString(PKG, "CognosClient.Log.Poll", status, uri));
      Thread.sleep(pollingMillis);
      if (isStopped.getAsBoolean()) {
        return false;
      }
    }
  }

  /**
   * @return the URL running a report: {@code <url>/rds/outputFormat/<type>/<id>/<format>?...}
   */
  URI outputFormatUri(
      String report, String format, List<Map.Entry<String, String>> prompts, boolean saveOutput) {
    StringBuilder query = new StringBuilder("?v=").append(VERSION).append("&async=MANUAL");
    if (saveOutput) {
      query.append("&saveOutput=true");
    }
    for (Map.Entry<String, String> prompt : prompts) {
      query
          .append("&p_")
          .append(URLEncoder.encode(prompt.getKey(), UTF_8))
          .append('=')
          .append(URLEncoder.encode(StringUtils.defaultString(prompt.getValue()), UTF_8));
    }
    return resource(
        "outputFormat/"
            + Source.of(report).toUrlPart()
            + "/"
            + URLEncoder.encode(format.trim(), UTF_8)
            + query);
  }

  /** Logs off when logged on, through the {@code auth/logoff} resource; errors are only logged. */
  @Override
  public void close() {
    try {
      if (loggedOn) {
        loggedOn = false;
        HttpResponse<String> response =
            sendForText(HttpRequest.newBuilder(resource("auth/logoff")).GET().build(), "logoff");
        log.logDebug(
            BaseMessages.getString(PKG, "CognosClient.Log.LoggedOff", response.statusCode()));
      }
    } catch (HopException e) {
      log.logDebug(BaseMessages.getString(PKG, "CognosClient.Log.LogoffFailed", e.getMessage()));
    } finally {
      // Its selector thread and its connections, else left until the garbage collection
      http.close();
    }
  }

  /**
   * @param pathAndQuery the resource, its source and its options, such as {@code
   *     outputFormats/path/Sales?v=3}, encoded
   * @return its URL
   */
  private URI resource(String pathAndQuery) {
    return URI.create(url + "/rds/" + pathAndQuery);
  }

  private <T> HttpResponse<T> send(
      HttpRequest request, HttpResponse.BodyHandler<T> handler, String what)
      throws HopException, InterruptedException {
    try {
      return http.send(request, handler);
    } catch (IOException e) {
      throw callError(what, e);
    }
  }

  /** Sends a request, its answer read as text, an interruption ending the call with an error. */
  private HttpResponse<String> sendForText(HttpRequest request, String what) throws HopException {
    try {
      HttpResponse<String> response = send(request, TEXT, what);
      if (log.isDebug()) {
        log.logDebug(
            BaseMessages.getString(
                PKG,
                "CognosClient.Log.Answer",
                what,
                response.statusCode(),
                StringUtils.abbreviate(response.body(), MAX_QUOTED)));
      }
      return response;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw callError(what, e);
    }
  }

  /** Sends a request expecting HTTP 200: the answer as text, else an error with its message. */
  private String getText(HttpRequest request, String what) throws HopException {
    HttpResponse<String> response = sendForText(request, what);
    if (response.statusCode() != 200) {
      throw httpError(what, response.statusCode(), response.body());
    }
    return response.body();
  }

  /**
   * Gets a resource that the server may answer later: as for a report, it may answer HTTP 202 or a
   * redirection, with a receipt giving the {@code sessionOutput} URL of the answer. The URL is
   * followed, polled while the answer isn't ready, until the answer itself.
   *
   * @return the answer as text
   * @throws HopException if the server fails, or doesn't give its answer in time
   */
  private String getFollowing(URI uri, String what) throws HopException {
    for (int poll = 0; ; poll++) {
      HttpResponse<String> response = sendForText(HttpRequest.newBuilder(uri).GET().build(), what);
      int status = response.statusCode();
      if (status == 200) {
        return response.body();
      }
      String location = isPending(status) ? locationOf(response.headers(), response.body()) : null;
      if (location == null || poll >= MAX_POLLS) {
        throw httpError(what, status, response.body());
      }
      uri = uri.resolve(location);
      log.logDebug(BaseMessages.getString(PKG, "CognosClient.Log.Follow", what, status, uri));
      if (status == 202) {
        try {
          Thread.sleep(POLLING_MILLIS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw callError(what, e);
        }
      }
    }
  }

  /**
   * @return the URL to follow: the {@code Location} header, else the {@code url} of the receipt in
   *     the answer, null when there is none
   */
  private static String locationOf(HttpHeaders headers, String body) {
    Optional<String> header = headers.firstValue("Location");
    if (header.isPresent()) {
      return header.get();
    }
    String text = StringUtils.trimToEmpty(body);
    if (!text.startsWith("<")) {
      return null;
    }
    try {
      return StringUtils.trimToNull(textOf(parse(text).getDocumentElement(), "url"));
    } catch (HopException e) {
      return null;
    }
  }

  private HopException callError(String what, Exception cause) {
    return callError(what, url, cause);
  }

  /** An error for a server that can't be called. */
  static HopException callError(String what, URI url, Exception cause) {
    return new HopException(
        BaseMessages.getString(PKG, "CognosClient.Error.Call", what, url), cause);
  }

  private static String readText(HttpResponse<InputStream> response) {
    try (InputStream body = response.body()) {
      return decode(body.readAllBytes(), response.headers());
    } catch (IOException e) {
      return "";
    }
  }

  /** Reads an answer as text, in its charset: see {@link #decode(byte[], HttpHeaders)}. */
  static final HttpResponse.BodyHandler<String> TEXT =
      info ->
          HttpResponse.BodySubscribers.mapping(
              HttpResponse.BodySubscribers.ofByteArray(), bytes -> decode(bytes, info.headers()));

  /** The charset of the pages of a server on Windows that tell none, such as an error page. */
  private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");

  /**
   * @param bytes an answer of the server
   * @param headers its headers
   * @return the answer as text: in the charset its {@code Content-Type} tells, else in UTF-8 when
   *     it is valid UTF-8, else in Windows-1252, as an error page of the dispatcher in French is
   */
  static String decode(byte[] bytes, HttpHeaders headers) {
    Charset declared = charsetOf(headers.firstValue("Content-Type").orElse(""));
    if (declared != null && !declared.equals(UTF_8)) {
      return new String(bytes, declared);
    }
    try {
      return UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      // Told UTF-8, or nothing, but written in the charset of Windows
      return new String(bytes, WINDOWS_1252);
    }
  }

  /** The charset of a {@code Content-Type}, such as {@code text/xml; charset=ISO-8859-1}. */
  private static Charset charsetOf(String contentType) {
    for (String parameter : contentType.split(";")) {
      String[] nameValue = parameter.trim().split("=", 2);
      if (nameValue.length == 2 && nameValue[0].trim().equalsIgnoreCase("charset")) {
        try {
          return Charset.forName(StringUtils.strip(nameValue[1].trim(), "\"'"));
        } catch (IllegalArgumentException e) {
          return null;
        }
      }
    }
    return null;
  }

  private HopException httpError(String what, int status, String body) {
    return httpError(what, url, status, body);
  }

  /** An error for an HTTP status, with the message of the server when it gives one. */
  static HopException httpError(String what, URI url, int status, String body) {
    if (status == 401 || status == 403) {
      return new HopException(
          BaseMessages.getString(PKG, "CognosClient.Error.Unauthorized", url, status, what));
    }
    return new HopException(
        BaseMessages.getString(PKG, "CognosClient.Error.Http", what, url, status, message(body)));
  }

  /**
   * The message of an answer of the server: when it is XML, the text of its fault and of all its
   * error messages, the general one first, then the details giving the cause, such as a missing
   * prompt; else its beginning.
   */
  static String message(String body) {
    String text = StringUtils.trimToEmpty(body);
    if (text.startsWith("<")) {
      try {
        Document document = parse(text);
        List<String> messages = new ArrayList<>();
        for (String name : List.of("faultstring", "messageString", "message")) {
          NodeList nodes = document.getElementsByTagNameNS("*", name);
          for (int i = 0; i < nodes.getLength(); i++) {
            String message = nodes.item(i).getTextContent().trim();
            if (!message.isEmpty() && !messages.contains(message)) {
              messages.add(message);
            }
          }
        }
        addTraceMessages(document, messages);
        if (!messages.isEmpty()) {
          // One message a line: the general one, then each detail giving the cause
          return String.join(Const.CR, messages);
        }
      } catch (HopException e) {
        // Not XML after all, quoted as it is
      }
    }
    return StringUtils.abbreviate(text.replaceAll("\\s+", " "), MAX_QUOTED);
  }

  /**
   * Adds the messages of the trace of an error: the Mashup Service keeps the cause of a failed
   * report, such as a prompt value in a wrong format, in the fault of the report service that it
   * quotes as text in its {@code trace}. Only the messages with a Cognos code are kept, not the
   * lines of its call stack.
   */
  private static void addTraceMessages(Document document, List<String> messages) {
    NodeList traces = document.getElementsByTagNameNS("*", "trace");
    for (int i = 0; i < traces.getLength(); i++) {
      Matcher matcher = TRACE_MESSAGE.matcher(traces.item(i).getTextContent());
      while (matcher.find()) {
        String message = matcher.group(1).trim();
        if (COGNOS_CODE.matcher(message).lookingAt()
            && !message.startsWith(TRACEBACK_CODE)
            && !messages.contains(message)) {
          messages.add(message);
        }
      }
    }
  }

  static Document parse(String xml) throws HopException {
    try {
      return XmlHandler.loadXmlString(StringUtils.defaultString(xml), true, false);
    } catch (HopXmlException e) {
      // The error of the parser, not the HopXmlException: its message quotes the whole answer
      throw new HopException(
          BaseMessages.getString(PKG, "CognosClient.Error.Parse"),
          e.getCause() == null ? e : e.getCause());
    }
  }

  static Element findElement(Node parent, String localName) {
    NodeList nodes =
        parent instanceof Document document
            ? document.getElementsByTagNameNS("*", localName)
            : ((Element) parent).getElementsByTagNameNS("*", localName);
    return nodes.getLength() == 0 ? null : (Element) nodes.item(0);
  }

  static String textOf(Element parent, String localName) {
    Element element = findElement(parent, localName);
    return element == null ? "" : element.getTextContent().trim();
  }

  /**
   * Encodes a path or a search path for a URL, keeping its slashes but those between quotes.
   *
   * @param path the path or the search path
   * @param singleQuotes true for a search path, where a name is between single or double quotes;
   *     false for a path, where an apostrophe is a letter of a name, such as {@code Rapports
   *     d'activité}, and only the double quotes of a {@code CAMID("...")} root are quotes
   * @return the encoded path
   */
  static String encodePath(String path, boolean singleQuotes) {
    StringBuilder encoded = new StringBuilder();
    StringBuilder segment = new StringBuilder();
    char quote = 0;
    for (char c : path.toCharArray()) {
      if (quote == 0 && ((singleQuotes && c == '\'') || c == '"')) {
        quote = c;
      } else if (c == quote) {
        quote = 0;
      }
      if (c == '/' && quote == 0) {
        encoded.append(encodeSegment(segment.toString())).append('/');
        segment.setLength(0);
      } else {
        segment.append(c);
      }
    }
    return encoded.append(encodeSegment(segment.toString())).toString();
  }

  private static String encodeSegment(String segment) {
    return URLEncoder.encode(segment, UTF_8).replace("+", "%20");
  }
}
