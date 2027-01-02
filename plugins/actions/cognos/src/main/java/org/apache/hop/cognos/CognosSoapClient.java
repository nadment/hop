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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import org.apache.commons.lang3.StringUtils;
import org.apache.hop.core.Const;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.logging.ILogChannel;
import org.apache.hop.core.xml.XmlHandler;
import org.apache.hop.i18n.BaseMessages;
import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Calls the SOAP interface of the BI Bus of a Cognos Analytics server, as its SDK describes it, for
 * what the REST interface of the Mashup Service doesn't offer: running a job, and listing the
 * reports, the jobs and the steps of a job in one query each.
 *
 * <p>The messages are posted to the dispatcher, the URL ending with {@code /bi/v1/disp}, in the RPC
 * encoded style of the WSDL. The logon answers a {@code biBusHeader} holding the CAM passport of
 * the session: it is sent back in the header of every next call. A job is run through the {@code
 * jobService}; its end and its status are read in its history, through the {@code
 * contentManagerService}.
 *
 * <pre>{@code
 * try (CognosSoapClient cognos = new CognosSoapClient(url, "LDAP", "hop", password, log)) {
 *   cognos.logon();
 *   JobRun run = cognos.runJob("/content/folder[@name='Sales']/jobDefinition[@name='Nightly']",
 *       List.of(), true, 10_000, () -> false);
 * }
 * }</pre>
 */
public final class CognosSoapClient implements AutoCloseable {

  private static final Class<?> PKG = CognosClient.class;

  private static final String SOAP_ENV = "http://schemas.xmlsoap.org/soap/envelope/";

  private static final String SOAP_ENC = "http://schemas.xmlsoap.org/soap/encoding/";

  private static final String BUS = "http://developer.cognos.com/schemas/bibus/3/";

  /** The version of the services of the WSDL, in their SOAP actions. */
  private static final String SERVICES_VERSION = "202004";

  /** The longest part of a message logged at the debug level. */
  private static final int MAX_LOGGED = 50_000;

  /** The statuses of a history while its run hasn't ended. */
  private static final Set<String> RUNNING = Set.of("pending", "executing", "");

  /** The severities of the details of a history that tell why a run failed. */
  private static final Set<String> FAILURES = Set.of("error", "fatal");

  /** A service of the BI Bus: its name, in the SOAP actions, and the namespace of its body. */
  private enum Service {
    CONTENT_MANAGER("contentManagerService"),
    JOB("jobService");

    private final String name;

    Service(String name) {
      this.name = name;
    }

    String soapAction(String suffix) {
      return "http://www.ibm.com/xmlns/prod/cognos/" + name + "/" + SERVICES_VERSION + "/" + suffix;
    }

    String bodyNamespace() {
      return "http://developer.cognos.com/schemas/" + name + "/1";
    }
  }

  /**
   * A job of the Content Store.
   *
   * @param label its path as the portal shows it, such as {@code Team Content/Sales/Nightly}
   * @param searchPath its search path, to run it with
   */
  public record JobEntry(String label, String searchPath) {}

  /**
   * How a run of a job ended.
   *
   * @param status the status of its history, such as {@code succeeded} or {@code failed}; {@code
   *     submitted} when the end wasn't waited for, {@code stopped} when the wait was stopped
   * @param messages the messages of its history telling why it failed, empty when it succeeded
   */
  public record JobRun(String status, List<String> messages) {

    /** The status of a run that succeeded, as its history tells it. */
    public static final String SUCCEEDED = "succeeded";

    /** The status of a run whose end wasn't waited for. */
    public static final String SUBMITTED = "submitted";

    /** The status of a run whose wait was stopped. */
    public static final String STOPPED = "stopped";

    /**
     * @return true when the run succeeded, or was submitted without waiting for its end
     */
    public boolean isSuccess() {
      return SUCCEEDED.equals(status) || SUBMITTED.equals(status);
    }
  }

  private final URI url;

  private final String namespace;

  private final String username;

  private final String password;

  private final ILogChannel log;

  private final HttpClient http;

  /** The header of the session, with its CAM passport, once logged on. */
  private String biBusHeader;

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
  public CognosSoapClient(
      String url, String namespace, String username, String password, ILogChannel log)
      throws HopException {
    this.url = CognosClient.toUri(url);
    this.namespace = StringUtils.trimToEmpty(namespace);
    this.username = StringUtils.trimToEmpty(username);
    this.password = StringUtils.defaultString(password);
    this.log = log;
    this.http = CognosClient.newHttpClient();
  }

  /**
   * Logs on with the namespace, the user and the password, through the {@code logon} of the {@code
   * contentManagerService}, and keeps the header of the session its answer gives. Without a user,
   * nothing is sent: the server is called anonymously.
   *
   * @throws HopException if the server can't be called or refuses the credentials
   */
  public void logon() throws HopException {
    if (username.isEmpty()) {
      return;
    }
    StringBuilder credential = new StringBuilder("<credential>");
    if (!namespace.isEmpty()) {
      credential.append("<namespace>").append(Const.escapeXml(namespace)).append("</namespace>");
    }
    credential
        .append("<username>")
        .append(Const.escapeXml(username))
        .append("</username><password>")
        .append(Const.escapeXml(password))
        .append("</password></credential>");
    String body =
        "<credentials xsi:type=\"bus:xmlEncodedXML\">"
            + Const.escapeXml(credential.toString())
            + "</credentials>"
            + emptyArray("roles", "bus:searchPathSingleObject");
    Document answer = call(Service.CONTENT_MANAGER, "", "logon", body, "logon");
    Element header = CognosClient.findElement(answer, "biBusHeader");
    if (header == null) {
      throw new HopException(
          BaseMessages.getString(PKG, "CognosSoapClient.Error.NoSession", username, url));
    }
    biBusHeader = serialize(header, "bus:biBusHeader");
    log.logDebug(BaseMessages.getString(PKG, "CognosClient.Log.LoggedOn", username, url));
  }

  /**
   * Lists the jobs the user can see, through a {@code query} of the Content Store.
   *
   * @return the jobs, sorted by their path as the portal shows it
   * @throws HopException if the server can't be called or refuses the query
   */
  public List<JobEntry> listJobs() throws HopException {
    List<JobEntry> jobs = new ArrayList<>();
    for (Map<String, String> item : query("//jobDefinition", List.of("searchPath"), "query jobs")) {
      String searchPath = item.get("searchPath");
      if (StringUtils.isNotBlank(searchPath)) {
        jobs.add(new JobEntry(labelOf(searchPath), searchPath));
      }
    }
    jobs.sort(Comparator.comparing(JobEntry::label, String.CASE_INSENSITIVE_ORDER));
    return jobs;
  }

  /**
   * Lists the reports and the report views the user can see, through a {@code query} of the Content
   * Store for each class: two calls, however many folders it holds.
   *
   * @return the reports, sorted by label
   * @throws HopException if the server can't be called or refuses the query
   */
  public List<ReportEntry> listReports() throws HopException {
    List<ReportEntry> reports = new ArrayList<>();
    for (String objectClass : List.of("report", "reportView")) {
      for (Map<String, String> item :
          query("//" + objectClass, List.of("searchPath"), "query " + objectClass)) {
        String searchPath = item.get("searchPath");
        if (StringUtils.isNotBlank(searchPath)) {
          reports.add(
              new ReportEntry(labelOf(searchPath), searchPath, objectClass.equals("reportView")));
        }
      }
    }
    reports.sort(Comparator.comparing(ReportEntry::label, String.CASE_INSENSITIVE_ORDER));
    return reports;
  }

  /**
   * A report of the Content Store.
   *
   * @param label its path as the portal shows it, such as {@code Team Content/Sales/Orders}
   * @param searchPath its search path, to run it with
   * @param isView true for a report view
   */
  public record ReportEntry(String label, String searchPath, boolean isView) {}

  /**
   * A step of a search path, such as {@code folder[@name='Sales']}, or {@code report[@name="Sales
   * d'été"]} for a name with an apostrophe.
   */
  private static final Pattern NAMED_STEP =
      Pattern.compile("\\w+\\[@name=(?:'((?:[^']|'')*)'|\"((?:[^\"]|\"\")*)\")\\]");

  /**
   * @param searchPath a search path, such as {@code
   *     /content/folder[@name='Sales']/report[@name='Orders']}
   * @return its path as the portal shows it: the names of its steps, {@code /content} being {@code
   *     Team Content} and the account of a user {@code ~}, such as {@code Team
   *     Content/Sales/Orders}
   */
  public static String labelOf(String searchPath) {
    List<String> names = new ArrayList<>();
    for (String step : stepsOf(searchPath)) {
      Matcher named = NAMED_STEP.matcher(step);
      if (named.matches()) {
        // A name with an apostrophe is between double quotes
        names.add(
            named.group(1) != null
                ? named.group(1).replace("''", "'")
                : named.group(2).replace("\"\"", "\""));
      } else if (step.equals("content")) {
        names.add("Team Content");
      } else if (step.startsWith("CAMID(")) {
        names.add("~");
      } else if (!step.isEmpty()) {
        names.add(step);
      }
    }
    return String.join("/", names);
  }

  /** The steps of a search path, a slash in a quoted name or in brackets being part of its step. */
  private static List<String> stepsOf(String searchPath) {
    List<String> steps = new ArrayList<>();
    StringBuilder step = new StringBuilder();
    // The quote a name is in, 0 out of a name
    char quote = 0;
    int depth = 0;
    for (char c : searchPath.toCharArray()) {
      if (quote != 0) {
        if (c == quote) {
          quote = 0;
        }
      } else if (c == '\'' || c == '"') {
        quote = c;
      } else if (c == '[' || c == '(') {
        depth++;
      } else if (c == ']' || c == ')') {
        depth--;
      } else if (c == '/' && depth == 0) {
        steps.add(step.toString());
        step.setLength(0);
        continue;
      }
      step.append(c);
    }
    steps.add(step.toString());
    return steps;
  }

  /**
   * Runs a job through the {@code jobService}, then, when asked, waits for its end in its history.
   *
   * @param job the search path of the job, such as {@code
   *     /content/folder[@name='Sales']/jobDefinition[@name='Nightly']}
   * @param parameters the values of the parameters of the job, by name, given to its steps
   * @param waitForEnd true to wait for the end of the job, false to return once it is submitted
   * @param pollingMillis how long to wait between two reads of its history
   * @param isStopped tells when to stop waiting: the job is then cancelled
   * @return how the run ended
   * @throws HopException if the server can't be called, refuses the job or fails to run it
   * @throws InterruptedException if the thread is interrupted
   */
  public JobRun runJob(
      String job,
      List<Map.Entry<String, String>> parameters,
      boolean waitForEnd,
      long pollingMillis,
      BooleanSupplier isStopped)
      throws HopException, InterruptedException {
    String path = searchPathOf(job);
    String body =
        "<objectPath xsi:type=\"bus:searchPathSingleObject\">"
            + Const.escapeXml(path)
            + "</objectPath>"
            + parameterValues(parameters)
            + emptyArray("options", "bus:option");
    Document reply = call(Service.JOB, ".session", "run", body, path);
    // The conversation goes on while the job service works on the request
    while (isWorking(reply)) {
      String conversation = conversationOf(reply, path);
      if (isStopped.getAsBoolean()) {
        cancel(conversation, path);
        return new JobRun(JobRun.STOPPED, List.of());
      }
      Thread.sleep(pollingMillis);
      reply =
          call(
              Service.JOB,
              ".absolute",
              "wait",
              conversation
                  + emptyArray("parameterValues", "bus:parameterValue")
                  + emptyArray("options", "bus:option"),
              path);
    }
    Element eventId = CognosClient.findElement(reply, "eventID");
    String event = eventId == null ? "" : eventId.getTextContent().trim();
    log.logDebug(BaseMessages.getString(PKG, "CognosSoapClient.Log.Submitted", path, event));
    if (!waitForEnd) {
      return new JobRun(JobRun.SUBMITTED, List.of());
    }
    return waitForHistory(path, event, pollingMillis, isStopped);
  }

  /**
   * Lists what the steps of a job run, through a {@code query} of its steps: the {@code stepObject}
   * of each {@code jobStepDefinition}. The steps of a job run by a step are listed too.
   *
   * @param job the search path, the store ID or the path of the job, as the portal shows it
   * @return the search paths of the reports and other objects the steps run, in the order of the
   *     steps, each once
   * @throws HopException if the server can't be called or refuses the query
   */
  public List<String> listJobSteps(String job) throws HopException {
    List<String> objects = new ArrayList<>();
    addJobSteps(searchPathOf(job), objects, new HashSet<>());
    return objects;
  }

  private void addJobSteps(String job, List<String> objects, Set<String> jobs) throws HopException {
    if (!jobs.add(job)) {
      return;
    }
    Element result = queryResult(job + "/jobStepDefinition", List.of("stepObject"), job);
    if (result == null) {
      return;
    }
    NodeList properties = result.getElementsByTagNameNS("*", "stepObject");
    for (int i = 0; i < properties.getLength(); i++) {
      NodeList paths = ((Element) properties.item(i)).getElementsByTagNameNS("*", "searchPath");
      for (int j = 0; j < paths.getLength(); j++) {
        // The server gives the search path of a referenced object by default, in its item
        String object = paths.item(j).getTextContent().trim();
        if (object.isEmpty()) {
          continue;
        }
        if (isJob(paths.item(j).getParentNode(), object)) {
          addJobSteps(object, objects, jobs);
        } else if (!objects.contains(object)) {
          objects.add(object);
        }
      }
    }
  }

  /**
   * @return true when the object referenced is a job: by the class of its item, else by the last
   *     step of its search path
   */
  private static boolean isJob(Node item, String searchPath) {
    String type =
        item instanceof Element element
            ? element.getAttributeNS(XMLConstants.W3C_XML_SCHEMA_INSTANCE_NS_URI, "type")
            : "";
    if (StringUtils.isNotEmpty(type)) {
      return StringUtils.substringAfter(type, ":").equals("jobDefinition")
          || type.equals("jobDefinition");
    }
    return searchPath.substring(searchPath.lastIndexOf('/') + 1).startsWith("jobDefinition[");
  }

  /**
   * @param object an object of the Content Store, a job, by its search path, its store ID or its
   *     path as the portal shows it, such as {@code Team Content/Sales/Orders}, {@code ~} being the
   *     My Folders of the user
   * @return its search path: a store ID is {@code storeID("i...")}; each step of a path is an
   *     object of any class with its name, under {@code /content}, whatever the name of the root in
   *     the language of the server
   */
  static String searchPathOf(String object) {
    CognosClient.Source source = CognosClient.Source.of(object);
    switch (source.type()) {
      case REPORT:
        return "storeID(\"" + source.id() + "\")";
      case SEARCH_PATH:
        return source.id();
      default:
        break;
    }
    String[] names = source.id().split("/");
    StringBuilder searchPath =
        new StringBuilder(names[0].equals("~") ? "~/folder[@name='My Folders']" : "/content");
    for (int i = 1; i < names.length; i++) {
      if (!names[i].isEmpty()) {
        searchPath.append("/*[@name=").append(quoted(names[i])).append(']');
      }
    }
    return searchPath.toString();
  }

  /** A name in a search path: between single quotes, else double quotes when it has one. */
  private static String quoted(String name) {
    if (name.indexOf('\'') < 0) {
      return "'" + name + "'";
    }
    return name.indexOf('"') < 0 ? "\"" + name + "\"" : "'" + name.replace("'", "''") + "'";
  }

  /** Reads the history of the run of the job until it ends, then its messages when it failed. */
  private JobRun waitForHistory(
      String job, String event, long pollingMillis, BooleanSupplier isStopped)
      throws HopException, InterruptedException {
    List<String> properties = List.of("searchPath", "eventID", "status", "requestedExecutionTime");
    while (true) {
      Map<String, String> history = null;
      for (Map<String, String> item : query(job + "/history", properties, job)) {
        // The history of this run, else the last one when the server gave no event
        if (event.isEmpty()
            ? history == null
                || StringUtils.compare(
                        item.get("requestedExecutionTime"), history.get("requestedExecutionTime"))
                    > 0
            : event.equals(item.get("eventID"))) {
          history = item;
        }
      }
      String status = history == null ? "" : StringUtils.trimToEmpty(history.get("status"));
      if (!RUNNING.contains(status)) {
        List<String> messages =
            JobRun.SUCCEEDED.equals(status)
                ? List.of()
                : failureMessages(history.get("searchPath"));
        return new JobRun(status, messages);
      }
      log.logDebug(BaseMessages.getString(PKG, "CognosSoapClient.Log.Running", job, status));
      Thread.sleep(pollingMillis);
      if (isStopped.getAsBoolean()) {
        return new JobRun(JobRun.STOPPED, List.of());
      }
    }
  }

  /** The details of a history telling why its run failed, its errors first, else all of them. */
  private List<String> failureMessages(String history) throws HopException {
    if (StringUtils.isBlank(history)) {
      return List.of();
    }
    List<String> errors = new ArrayList<>();
    List<String> all = new ArrayList<>();
    for (Map<String, String> item :
        query(history + "//historyDetail", List.of("detail", "severity"), history)) {
      String detail = StringUtils.trimToEmpty(item.get("detail"));
      if (!detail.isEmpty() && !all.contains(detail)) {
        all.add(detail);
        if (FAILURES.contains(StringUtils.trimToEmpty(item.get("severity")))) {
          errors.add(detail);
        }
      }
    }
    return errors.isEmpty() ? all : errors;
  }

  private void cancel(String conversation, String job) {
    try {
      call(Service.JOB, ".control", "cancel", conversation, job);
    } catch (HopException e) {
      log.logDebug(e.getMessage());
    }
  }

  private static boolean isWorking(Document reply) {
    Element status = CognosClient.findElement(reply, "status");
    String text = status == null ? "" : status.getTextContent().trim();
    return "working".equals(text) || "stillWorking".equals(text);
  }

  /** The request of the reply, to go on with the conversation: its {@code primaryRequest}. */
  private static String conversationOf(Document reply, String job) throws HopException {
    Element request = CognosClient.findElement(reply, "primaryRequest");
    if (request == null) {
      throw new HopException(BaseMessages.getString(PKG, "CognosSoapClient.Error.NoRequest", job));
    }
    return serialize(request, "conversation");
  }

  /**
   * Queries the Content Store.
   *
   * @return the objects found, each its properties by name
   */
  private List<Map<String, String>> query(String searchPath, List<String> properties, String what)
      throws HopException {
    List<Map<String, String>> items = new ArrayList<>();
    Element result = queryResult(searchPath, properties, what);
    if (result == null) {
      return items;
    }
    for (Node node = result.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element item) {
        Map<String, String> values = new HashMap<>();
        for (String property : properties) {
          values.put(property, CognosClient.textOf(item, property));
        }
        items.add(values);
      }
    }
    return items;
  }

  /** Queries the Content Store: the {@code result} of the answer, null when there is none. */
  private Element queryResult(String searchPath, List<String> properties, String what)
      throws HopException {
    Document answer =
        call(Service.CONTENT_MANAGER, "", "query", queryParts(searchPath, properties), what);
    return CognosClient.findElement(answer, "result");
  }

  /** The parts of a query of the search path, for its properties, unsorted. */
  private static String queryParts(String searchPath, List<String> properties) {
    StringBuilder parts =
        new StringBuilder("<searchPath xsi:type=\"bus:searchPathMultipleObject\">")
            .append(Const.escapeXml(searchPath))
            .append("</searchPath><properties xsi:type=\"SOAP-ENC:Array\"")
            .append(" SOAP-ENC:arrayType=\"bus:propEnum[")
            .append(properties.size())
            .append("]\">");
    for (String property : properties) {
      parts.append("<item xsi:type=\"bus:propEnum\">").append(property).append("</item>");
    }
    return parts
        .append("</properties>")
        .append(emptyArray("sortBy", "bus:sort"))
        .append("<options xsi:type=\"bus:queryOptions\"/>")
        .toString();
  }

  /**
   * Posts a message to a service and reads its answer.
   *
   * @param service the service
   * @param actionSuffix the suffix of its SOAP action, as the WSDL gives it
   * @param operation the operation
   * @param parts the parts of the message, as XML
   * @param what what is called, for the messages
   * @return the answer
   * @throws HopException if the server can't be called or answers a fault
   */
  private Document call(
      Service service, String actionSuffix, String operation, String parts, String what)
      throws HopException {
    String envelope =
        "<SOAP-ENV:Envelope xmlns:SOAP-ENV=\""
            + SOAP_ENV
            + "\" xmlns:SOAP-ENC=\""
            + SOAP_ENC
            + "\" xmlns:xsi=\""
            + XMLConstants.W3C_XML_SCHEMA_INSTANCE_NS_URI
            + "\" xmlns:xs=\""
            + XMLConstants.W3C_XML_SCHEMA_NS_URI
            + "\" xmlns:bus=\""
            + BUS
            + "\" SOAP-ENV:encodingStyle=\""
            + SOAP_ENC
            + "\">"
            + (biBusHeader == null ? "" : "<SOAP-ENV:Header>" + biBusHeader + "</SOAP-ENV:Header>")
            + "<SOAP-ENV:Body><op:"
            + operation
            + " xmlns:op=\""
            + service.bodyNamespace()
            + "\">"
            + parts
            + "</op:"
            + operation
            + "></SOAP-ENV:Body></SOAP-ENV:Envelope>";
    log.logDebug(
        BaseMessages.getString(
            PKG, "CognosSoapClient.Log.Call", service.name, operation, what, url));
    HttpRequest request =
        HttpRequest.newBuilder(url)
            .header("Content-Type", "text/xml; charset=utf-8")
            .header("SOAPAction", "\"" + service.soapAction(actionSuffix) + "\"")
            .POST(HttpRequest.BodyPublishers.ofString(envelope, UTF_8))
            .build();
    HttpResponse<String> response;
    try {
      response = http.send(request, CognosClient.TEXT);
    } catch (IOException e) {
      throw callError(what, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw callError(what, e);
    }
    String answer = response.body();
    if (log.isDebug()) {
      log.logDebug(
          BaseMessages.getString(
              PKG,
              "CognosClient.Log.Answer",
              service.name + " " + operation,
              response.statusCode(),
              StringUtils.abbreviate(answer, MAX_LOGGED)));
    }
    if (response.statusCode() == 200) {
      try {
        Document document = CognosClient.parse(answer);
        if (CognosClient.findElement(document, "Fault") == null) {
          return document;
        }
      } catch (HopException e) {
        // Not XML: told below
      }
    }
    throw CognosClient.httpError(what, url, response.statusCode(), answer);
  }

  private HopException callError(String what, Exception cause) {
    return CognosClient.callError(what, url, cause);
  }

  /** An empty SOAP encoded array. */
  private static String emptyArray(String name, String itemType) {
    return "<" + name + " xsi:type=\"SOAP-ENC:Array\" SOAP-ENC:arrayType=\"" + itemType + "[0]\"/>";
  }

  /** The values of the parameters, each a single value used and displayed as it is. */
  static String parameterValues(List<Map.Entry<String, String>> parameters) {
    StringBuilder xml =
        new StringBuilder("<parameterValues xsi:type=\"SOAP-ENC:Array\"")
            .append(" SOAP-ENC:arrayType=\"bus:parameterValue[")
            .append(parameters.size())
            .append("]\">");
    for (Map.Entry<String, String> parameter : parameters) {
      String value = Const.escapeXml(StringUtils.defaultString(parameter.getValue()));
      xml.append("<item xsi:type=\"bus:parameterValue\"><name xsi:type=\"xs:string\">")
          .append(Const.escapeXml(parameter.getKey()))
          .append("</name><value xsi:type=\"SOAP-ENC:Array\"")
          .append(" SOAP-ENC:arrayType=\"bus:parmValueItem[1]\">")
          .append("<item xsi:type=\"bus:simpleParmValueItem\">")
          .append("<inclusive xsi:type=\"xs:boolean\">true</inclusive>")
          .append("<display xsi:type=\"xs:string\">")
          .append(value)
          .append("</display><use xsi:type=\"xs:string\">")
          .append(value)
          .append("</use></item></value></item>");
    }
    return xml.append("</parameterValues>").toString();
  }

  /**
   * An element of an answer, to send it back: renamed, with the namespaces of its answer declared
   * on it, since its {@code xsi:type} values use their prefixes.
   */
  static String serialize(Element element, String name) throws HopException {
    Document document = XmlHandler.createDocumentBuilder(true, false).newDocument();
    Element copy = (Element) document.importNode(element, true);
    document.appendChild(copy);
    for (Node node = element; node instanceof Element ancestor; node = node.getParentNode()) {
      NamedNodeMap attributes = ancestor.getAttributes();
      for (int i = 0; i < attributes.getLength(); i++) {
        Attr attribute = (Attr) attributes.item(i);
        if (XMLConstants.XMLNS_ATTRIBUTE_NS_URI.equals(attribute.getNamespaceURI())
            && !copy.hasAttributeNS(
                XMLConstants.XMLNS_ATTRIBUTE_NS_URI, attribute.getLocalName())) {
          copy.setAttributeNS(
              XMLConstants.XMLNS_ATTRIBUTE_NS_URI, attribute.getName(), attribute.getValue());
        }
      }
    }
    int colon = name.indexOf(':');
    Element renamed =
        (Element)
            document.renameNode(
                copy, colon < 0 ? null : BUS, colon < 0 ? name : name.substring(colon + 1));
    if (colon > 0) {
      renamed.setPrefix(name.substring(0, colon));
    }
    return XmlHandler.getXmlString(document, true, false);
  }

  /** Logs off when logged on, through the {@code logoff} of the {@code contentManagerService}. */
  @Override
  public void close() {
    try {
      if (biBusHeader != null) {
        call(Service.CONTENT_MANAGER, "", "logoff", "", "logoff");
      }
    } catch (HopException e) {
      log.logDebug(e.getMessage());
    } finally {
      biBusHeader = null;
      // Its selector thread and its connections, else left until the garbage collection
      http.close();
    }
  }
}
