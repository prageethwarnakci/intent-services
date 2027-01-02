package com.intentplatform.intentintelligencems.adapter.binding;

import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingProperties.DomainCapability;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingProperties.IntelligenceAdapter;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingProperties.Timeouts;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Selects and validates adapter bindings by specKey and major track (contract section 2, Lookup and
 * binding). The key is the specKey plus the major of the specification version; the specification
 * id is opaque and never an input. Every failure to find a usable binding fails closed with {@link
 * #KNOWLEDGE_LOOKUP_ERROR} and no call, and a major track never falls back to another major's
 * entry. A rejected entry fails its own major track closed as if it had no binding, so the specKey
 * default does not rescue it.
 */
public final class AdapterBindingRegistry {

  /** The fail-closed reason code of every selection that yields no usable binding. */
  public static final String KNOWLEDGE_LOOKUP_ERROR = "KNOWLEDGE_LOOKUP_ERROR";

  static final String LOOKUP_VERSION_INVALID = "LOOKUP_VERSION_INVALID";
  static final String LOOKUP_NO_BINDING = "LOOKUP_NO_BINDING";
  static final String LOOKUP_BINDING_REJECTED = "LOOKUP_BINDING_REJECTED";
  static final String LOOKUP_NO_ADAPTER = "LOOKUP_NO_ADAPTER";

  static final String BINDING_ENDPOINT_SUFFIX = "BINDING_ENDPOINT_SUFFIX";
  static final String BINDING_SHARED_ADDRESS = "BINDING_SHARED_ADDRESS";
  static final String BINDING_HOSTING = "BINDING_HOSTING";
  static final String BINDING_ADAPTER_ID_FORMAT = "BINDING_ADAPTER_ID_FORMAT";
  // The next three rules are labels of this service: the contract fixes the contract version,
  // bounds
  // the timeouts (RESIL-07) and names the binding fields but gives these checks no rule id of its
  // own.
  static final String BINDING_CONTRACT_VERSION = "BINDING_CONTRACT_VERSION";
  static final String BINDING_TIMEOUTS = "BINDING_TIMEOUTS";
  static final String BINDING_INCOMPLETE = "BINDING_INCOMPLETE";

  private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(2);
  private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(10);
  private static final String OPTION_A = "option-a";

  /** The only contract major this client speaks; the response validator always uses its schema. */
  private static final String CONTRACT_VERSION = "1";

  /** {@code <major>.<minor>}, both whole numbers above 0, as ID MS assigns it. */
  private static final Pattern VERSION = Pattern.compile("([1-9][0-9]*)\\.[1-9][0-9]*");

  private static final Pattern LOWER_KEBAB_CASE = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");

  private final List<Slot> slots;
  private final List<Rejection> rejections;

  /** Validates every configured entry; a rejected entry is recorded, never thrown. */
  public AdapterBindingRegistry(AdapterBindingProperties properties) {
    List<Candidate> candidates =
        properties.domainCapabilities().stream().map(AdapterBindingRegistry::candidate).toList();
    List<Slot> built = new ArrayList<>();
    List<Rejection> rejected = new ArrayList<>();
    for (Candidate candidate : candidates) {
      DomainCapability entry = candidate.entry();
      if (entry.intelligenceAdapter() == null) {
        built.add(new Slot(entry.specKey(), entry.major(), null, false));
        continue;
      }
      List<String> violations = violations(candidate, candidates);
      violations.forEach(rule -> rejected.add(new Rejection(entry.specKey(), entry.major(), rule)));
      built.add(
          new Slot(
              entry.specKey(),
              entry.major(),
              violations.isEmpty() ? binding(candidate) : null,
              !violations.isEmpty()));
    }
    this.slots = List.copyOf(built);
    this.rejections = List.copyOf(rejected);
  }

  /**
   * Selects by the major of version, else the specKey default; the specification id is no input.
   */
  public Selection select(String specKey, String version) {
    Integer major = majorOf(version);
    if (major == null) {
      return failClosed(LOOKUP_VERSION_INVALID);
    }
    Slot selected = null;
    if (specKey != null) {
      for (Slot slot : slots) {
        if (specKey.equals(slot.specKey()) && major.equals(slot.major())) {
          selected = slot;
          break;
        }
      }
      if (selected == null) {
        for (Slot slot : slots) {
          if (specKey.equals(slot.specKey()) && slot.major() == null) {
            selected = slot;
            break;
          }
        }
      }
    }
    if (selected == null) {
      return failClosed(LOOKUP_NO_BINDING);
    }
    if (selected.rejected()) {
      return failClosed(LOOKUP_BINDING_REJECTED);
    }
    if (selected.binding() == null) {
      return failClosed(LOOKUP_NO_ADAPTER);
    }
    return new Selection.Bound(selected.binding(), major);
  }

  /** The entries validation rejected, each with the rule it broke. */
  public List<Rejection> rejections() {
    return rejections;
  }

  private static Selection failClosed(String rule) {
    return new Selection.FailedClosed(KNOWLEDGE_LOOKUP_ERROR, rule);
  }

  /** The whole number before the first dot, or null when version is not {@code <major>.<minor>}. */
  private static Integer majorOf(String version) {
    if (version == null) {
      return null;
    }
    Matcher matcher = VERSION.matcher(version);
    if (!matcher.matches()) {
      return null;
    }
    try {
      return Integer.valueOf(matcher.group(1));
    } catch (NumberFormatException tooLarge) {
      return null;
    }
  }

  private static Candidate candidate(DomainCapability entry) {
    IntelligenceAdapter adapter = entry.intelligenceAdapter();
    return new Candidate(entry, adapter == null ? null : parseEndpoint(adapter.endpoint()));
  }

  /**
   * The call goes to the endpoint with {@code /knowledge} appended to its path, so only an absolute
   * http or https URI with a host, no user information and no fragment can be called; any other
   * endpoint has no address. A query string is allowed and travels with the call.
   */
  private static URI parseEndpoint(String endpoint) {
    if (endpoint == null) {
      return null;
    }
    try {
      URI uri = new URI(endpoint);
      return isHttpOrHttps(uri)
              && uri.getHost() != null
              && uri.getRawUserInfo() == null
              && uri.getRawFragment() == null
          ? uri
          : null;
    } catch (URISyntaxException notAUrl) {
      return null;
    }
  }

  private static boolean isHttpOrHttps(URI uri) {
    String scheme = uri.getScheme();
    return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
  }

  /** The rules the entry's binding breaks, in the order of the contract's validation sentence. */
  private static List<String> violations(Candidate candidate, List<Candidate> all) {
    IntelligenceAdapter adapter = candidate.entry().intelligenceAdapter();
    List<String> broken = new ArrayList<>();
    if (endpointSuffixFails(candidate.endpoint(), adapter.contractVersion())) {
      broken.add(BINDING_ENDPOINT_SUFFIX);
    }
    if (!CONTRACT_VERSION.equals(adapter.contractVersion())) {
      broken.add(BINDING_CONTRACT_VERSION);
    }
    if (sharesAddress(candidate, all)) {
      broken.add(BINDING_SHARED_ADDRESS);
    }
    if (!OPTION_A.equals(adapter.hosting())) {
      broken.add(BINDING_HOSTING);
    }
    if (adapter.adapterId() == null || !LOWER_KEBAB_CASE.matcher(adapter.adapterId()).matches()) {
      broken.add(BINDING_ADAPTER_ID_FORMAT);
    }
    if (timeoutsFail(adapter.timeouts())) {
      broken.add(BINDING_TIMEOUTS);
    }
    if (isBlank(adapter.owner())
        || adapter.maxCandidates() == null
        || adapter.maxCandidates() < 1) {
      broken.add(BINDING_INCOMPLETE);
    }
    return broken;
  }

  private static boolean endpointSuffixFails(URI endpoint, String contractVersion) {
    return endpoint == null
        || contractVersion == null
        || !endpoint.getRawPath().endsWith("/v" + contractVersion);
  }

  /** Two entries of one specKey, the default included, never share an endpoint address. */
  private static boolean sharesAddress(Candidate candidate, List<Candidate> all) {
    if (candidate.endpoint() == null) {
      return false;
    }
    String own = address(candidate.endpoint());
    for (Candidate other : all) {
      if (other != candidate
          && other.endpoint() != null
          && Objects.equals(other.entry().specKey(), candidate.entry().specKey())
          && own.equals(address(other.endpoint()))) {
        return true;
      }
    }
    return false;
  }

  /** The address of an endpoint: scheme, host, port and path; a query string is not part of it. */
  private static String address(URI endpoint) {
    String scheme = endpoint.getScheme().toLowerCase(Locale.ROOT);
    int port = endpoint.getPort();
    boolean defaultPort =
        port == -1
            || ("http".equals(scheme) && port == 80)
            || ("https".equals(scheme) && port == 443);
    return scheme
        + "://"
        + endpoint.getHost().toLowerCase(Locale.ROOT)
        + (defaultPort ? "" : ":" + port)
        + endpoint.getRawPath();
  }

  private static boolean timeoutsFail(Timeouts timeouts) {
    return outOfRange(connectTimeout(timeouts), DEFAULT_CONNECT_TIMEOUT)
        || outOfRange(requestTimeout(timeouts), DEFAULT_REQUEST_TIMEOUT);
  }

  /** A timeout must be positive and at most its default, which is also its limit (RESIL-07). */
  private static boolean outOfRange(Duration timeout, Duration limit) {
    return timeout.isNegative() || timeout.isZero() || timeout.compareTo(limit) > 0;
  }

  private static Duration connectTimeout(Timeouts timeouts) {
    return timeouts == null || timeouts.connect() == null
        ? DEFAULT_CONNECT_TIMEOUT
        : timeouts.connect();
  }

  private static Duration requestTimeout(Timeouts timeouts) {
    return timeouts == null || timeouts.request() == null
        ? DEFAULT_REQUEST_TIMEOUT
        : timeouts.request();
  }

  private static boolean isBlank(String text) {
    return text == null || text.isBlank();
  }

  private static AdapterBinding binding(Candidate candidate) {
    DomainCapability entry = candidate.entry();
    IntelligenceAdapter adapter = entry.intelligenceAdapter();
    return new AdapterBinding(
        entry.specKey(),
        entry.major(),
        adapter.adapterId(),
        adapter.owner(),
        adapter.hosting(),
        candidate.endpoint(),
        adapter.contractVersion(),
        connectTimeout(adapter.timeouts()),
        requestTimeout(adapter.timeouts()),
        adapter.maxCandidates(),
        adapter.knowledgeKinds() == null ? List.of() : adapter.knowledgeKinds(),
        Boolean.TRUE.equals(adapter.acceptsContext()));
  }

  /** A configured entry with its endpoint parsed once; the endpoint is null when unusable. */
  private record Candidate(DomainCapability entry, URI endpoint) {}

  /**
   * One configured entry as selection sees it: the validated binding, or none when the entry has no
   * adapter or was rejected.
   */
  private record Slot(String specKey, Integer major, AdapterBinding binding, boolean rejected) {}

  /** The result of a selection: a binding to call, or a fail-closed result with no call. */
  public sealed interface Selection {

    /** A validated binding and the major parsed from the version. */
    record Bound(AdapterBinding binding, int major) implements Selection {}

    /** No call is made; the reason code is KNOWLEDGE_LOOKUP_ERROR and the rule says why. */
    record FailedClosed(String reasonCode, String rule) implements Selection {}
  }

  /** A rejected entry: its specKey, its major (null for the default) and the rule it broke. */
  public record Rejection(String specKey, Integer major, String rule) {}
}
