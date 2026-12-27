import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.RequestPath;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.util.LinkedMultiValueMap;
import org.yaml.snakeyaml.Yaml;
import run.halo.app.core.extension.Role.PolicyRule;
import run.halo.app.security.authorization.AttributesRecord;
import run.halo.app.security.authorization.RbacRequestEvaluation;
import run.halo.app.security.authorization.RequestInfoFactory;

/** Run against a locally supplied Halo executable JAR, without a running site or credentials. */
public class HaloPermissions {
  private static final String BASE = "/apis/console.api.halo-ai-console.halo.run/v1alpha1";
  private static final String PREFIX = "role-template-halo-ai-console-";
  private static final Set<String> ADMIN = Set.of("GET /global-settings", "GET /call-logs/all",
    "GET /audit-logs/all", "GET /migration/legacy/status", "POST /migration/legacy");

  public static void main(String[] args) throws Exception {
    var rules = readRules();
    var own = rules.get(PREFIX + "view-and-manage-own");
    var audit = new ArrayList<>(own);
    audit.addAll(rules.get(PREFIX + "audit"));
    var admin = new ArrayList<>(own);
    admin.addAll(rules.get(PREFIX + "admin"));
    var routes = Files.readString(Path.of("plugin-halo-ai-console/src/main/java/io/github/joshuajj/"
      + "haloaiconsole/api/HaloAiConsoleEndpoint.java"));
    var matcher = Pattern.compile("\\.(GET|POST|PUT|DELETE|PATCH)\\(\"([^\"]+)\", this::").matcher(routes);
    var count = 0;
    while (matcher.find()) {
      String verb = matcher.group(1), path = matcher.group(2), route = verb + " " + path;
      var request = request(verb, BASE + path.replace("{name}", "sample-1"));
      // Halo parses /call-logs/all as get on call-logs and /audit-logs/all as get
      // on audit-logs. Limit both ordinary permissions to list. Handlers also check admin.
      var ownAllowed = !ADMIN.contains(route) && !route.startsWith("GET /audit-logs")
        && !route.equals("POST /call-logs");
      boolean auditAllowed = ownAllowed || route.equals("GET /audit-logs");
      check(request, own, ownAllowed);
      check(request, audit, auditAllowed);
      check(request, admin, !route.equals("POST /call-logs"));
      check(request, List.of(), false);
      System.out.printf("%-42s %s %s%n", route, request.getVerb(),
        request.isResourceRequest() ? request.getResource() + "/" + request.getSubresource() : "non-resource");
      count++;
    }
    if (count != 27) throw new AssertionError("Review the endpoint inventory before changing count: " + count);
    check(request("GET", "/apis/console.api.aifoundation.halo.run/v1alpha1/model-options"), own, true);
    var slots = "/apis/console.api.aifoundation.halo.run/v1alpha1/default-model-slots";
    for (var role : List.of(own, audit, admin)) {
      check(request("GET", slots), role, true);
      for (var method : List.of("POST", "PUT", "PATCH", "DELETE")) {
        check(request(method, slots), role, false);
      }
    }
    check(request("GET", slots), List.of(), false);
    check(request("POST", "/apis/api.storage.halo.run/v1alpha1/attachments/upload"), own, false);
    System.out.println("PASS: " + count + " plugin routes, model discovery and native upload restriction");
  }

  static void check(AttributesRecord request, List<PolicyRule> rules, boolean allowed) {
    if (new RbacRequestEvaluation().rulesAllow(request, rules) != allowed) {
      throw new AssertionError(request.getPath() + " " + request.getVerb() + " expected " + allowed
        + " (role with " + rules.size() + " rules, resource=" + request.isResourceRequest()
        + ", " + request.getResource() + "/" + request.getSubresource() + ")");
    }
  }

  static AttributesRecord request(String verb, String path) {
    var request = (ServerHttpRequest) Proxy.newProxyInstance(HaloPermissions.class.getClassLoader(),
      new Class<?>[] {ServerHttpRequest.class}, (proxy, method, values) -> switch (method.getName()) {
        case "getMethod" -> HttpMethod.valueOf(verb);
        case "getPath" -> RequestPath.parse(path, "");
        case "getQueryParams" -> new LinkedMultiValueMap<>();
        case "getHeaders" -> new HttpHeaders();
        default -> throw new UnsupportedOperationException(method.getName());
      });
    return new AttributesRecord(RequestInfoFactory.INSTANCE.newRequestInfo(request));
  }

  @SuppressWarnings("unchecked")
  static Map<String, List<PolicyRule>> readRules() throws Exception {
    var result = new HashMap<String, List<PolicyRule>>();
    var path = Path.of("plugin-halo-ai-console/extensions/roleTemplates.yaml");
    for (var value : new Yaml().loadAll(Files.readString(path))) {
      var doc = (Map<String, Object>) value;
      var name = ((Map<String, String>) doc.get("metadata")).get("name");
      var rules = (List<Map<String, List<String>>>) doc.get("rules");
      result.put(name, rules.stream().map(rule -> new PolicyRule(field(rule, "apiGroups"),
        field(rule, "resources"), field(rule, "resourceNames"), field(rule, "nonResourceURLs"),
        field(rule, "verbs"))).toList());
    }
    return result;
  }

  static String[] field(Map<String, List<String>> rule, String key) {
    return rule.getOrDefault(key, List.of()).toArray(String[]::new);
  }
}
