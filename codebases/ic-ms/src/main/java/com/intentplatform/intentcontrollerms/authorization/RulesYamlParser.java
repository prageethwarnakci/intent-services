package com.intentplatform.intentcontrollerms.authorization;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.resolver.Resolver;

/**
 * The safe parse of the group rules file, which is untrusted input to start-up (it arrives in a
 * ConfigMap). The result is plain data only: maps keyed by text, lists, strings, booleans, numbers
 * and nulls. No application type is instantiated and no tag that names a class is honoured.
 *
 * <p>Every defect, including the ones SnakeYAML reports as its own exception types, leaves as an
 * {@link InvalidGroupRulesException}. The bounds are those of {@link GroupRulesLoader}.
 */
final class RulesYamlParser {

  /** The longest part of a SnakeYAML message that is repeated in ours. */
  private static final int MAX_DETAIL_LENGTH = 200;

  private RulesYamlParser() {}

  static Map<String, Object> parse(byte[] fileBytes) {
    GroupRulesLoader.requireWithinSizeBound(fileBytes);
    String text = decodeUtf8(fileBytes);
    Object root;
    try {
      root = newYaml().load(text);
    } catch (InvalidGroupRulesException refusal) {
      throw refusal;
    } catch (RuntimeException failure) {
      // SnakeYAML reports nearly every defect as a YAMLException; any other runtime failure of
      // the parse is an unusable file just the same, and start-up must see one exception type.
      throw new InvalidGroupRulesException(
          "The group rules file is not valid YAML: " + describe(failure), failure);
    }
    if (root == null) {
      return Map.of();
    }
    if (!(root instanceof Map<?, ?>)) {
      throw new InvalidGroupRulesException(
          "The group rules file must be a mapping of mode, unconfiguredDefault and groups");
    }
    @SuppressWarnings("unchecked") // every key is text: see RulesConstructor#flattenMapping
    Map<String, Object> tree = (Map<String, Object>) root;
    return tree;
  }

  private static Yaml newYaml() {
    LoaderOptions options = new LoaderOptions();
    options.setAllowDuplicateKeys(false);
    options.setMaxAliasesForCollections(GroupRulesLoader.MAX_ALIASES);
    options.setNestingDepthLimit(GroupRulesLoader.MAX_NESTING_DEPTH);
    options.setCodePointLimit(GroupRulesLoader.MAX_DOCUMENT_BYTES);
    // The default tag inspector refuses every global tag; the constructor below also has no
    // constructor for a tag that names a class.
    DumperOptions unusedForLoading = new DumperOptions();
    return new Yaml(
        new RulesConstructor(options),
        new Representer(unusedForLoading),
        unusedForLoading,
        options,
        new RulesResolver());
  }

  /** Decodes strictly: bytes that are not UTF-8 are a defect, not replacement characters. */
  private static String decodeUtf8(byte[] fileBytes) {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(fileBytes))
          .toString();
    } catch (CharacterCodingException e) {
      throw new InvalidGroupRulesException("The group rules file is not valid UTF-8 text", e);
    }
  }

  /**
   * What went wrong, without the source snippet SnakeYAML adds to its own messages: the problem and
   * where it is, so the message never carries file content beyond the offending key or value.
   */
  private static String describe(RuntimeException failure) {
    if (failure instanceof MarkedYAMLException marked && marked.getProblem() != null) {
      Mark mark =
          marked.getProblemMark() != null ? marked.getProblemMark() : marked.getContextMark();
      String where = mark == null ? "" : " (line " + (mark.getLine() + 1) + ")";
      return GroupRulesLoader.printable(marked.getProblem(), MAX_DETAIL_LENGTH) + where;
    }
    return GroupRulesLoader.printable(String.valueOf(failure.getMessage()), MAX_DETAIL_LENGTH);
  }

  /**
   * YAML 1.2 booleans: only {@code true} and {@code false}. The default resolver is YAML 1.1 and
   * reads an unquoted {@code off}, {@code on}, {@code yes} or {@code no} as a boolean, which would
   * turn the {@code mode: off} the chart renders into {@code false}. Here those four stay text, so
   * {@code mode: off} is the mode {@code off} and {@code mode: false} is still refused. Timestamps
   * and the merge key are not resolved either: they stay text, so the merge key {@code <<} is just
   * an unknown key.
   */
  private static final class RulesResolver extends Resolver {

    private static final Pattern BOOLEAN =
        Pattern.compile("^(?:true|True|TRUE|false|False|FALSE)$");

    @Override
    protected void addImplicitResolvers() {
      addImplicitResolver(Tag.BOOL, BOOLEAN, "tTfF", 5);
      addImplicitResolver(Tag.INT, INT, "-+0123456789");
      addImplicitResolver(Tag.FLOAT, FLOAT, "-+0123456789.");
      addImplicitResolver(Tag.NULL, NULL, "~nN\0", 10);
      addImplicitResolver(Tag.NULL, EMPTY, null, 10);
    }
  }

  private static final class RulesConstructor extends SafeConstructor {

    RulesConstructor(LoaderOptions options) {
      super(options);
      // Plain data only: an explicit tag for any of these has no constructor and is refused.
      yamlConstructors.remove(Tag.BINARY);
      yamlConstructors.remove(Tag.TIMESTAMP);
      yamlConstructors.remove(Tag.OMAP);
      yamlConstructors.remove(Tag.PAIRS);
      yamlConstructors.remove(Tag.SET);
    }

    /**
     * Every mapping key is the text as written, whatever it looks like: a group id such as {@code
     * 0123} stays {@code "0123"} instead of becoming an octal number, and a key that is not a
     * scalar is refused. A repeated key is refused here because duplicates are not allowed. Merge
     * keys are not applied.
     */
    @Override
    protected void flattenMapping(MappingNode node) {
      for (NodeTuple entry : node.getValue()) {
        Node key = entry.getKeyNode();
        if (!(key instanceof ScalarNode)) {
          throw new InvalidGroupRulesException(
              "A key in the group rules file (line "
                  + (key.getStartMark().getLine() + 1)
                  + ") is not text");
        }
        key.setTag(Tag.STR);
      }
      processDuplicateKeys(node);
    }

    /** Every scalar, key or value, is bounded before it is turned into any value. */
    @Override
    protected String constructScalar(ScalarNode node) {
      String value = node.getValue();
      if (value.length() > GroupRulesLoader.MAX_SCALAR_LENGTH) {
        throw new InvalidGroupRulesException(
            "A value in the group rules file ("
                + value.length()
                + " characters, line "
                + (node.getStartMark().getLine() + 1)
                + ") is longer than the limit of "
                + GroupRulesLoader.MAX_SCALAR_LENGTH
                + " characters");
      }
      return value;
    }
  }
}
