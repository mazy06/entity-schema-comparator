package schema;

import java.io.*;
import java.util.*;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.*;
import org.xml.sax.helpers.DefaultHandler;
import org.yaml.snakeyaml.*;
import org.yaml.snakeyaml.nodes.*;

/** A changelog element, whatever its syntax: XML, YAML and JSON all become this tree. */
final class Node {
    final String name;
    final int line;
    final Map<String, String> attrs = new LinkedHashMap<>();
    final List<Node> children = new ArrayList<>();
    String text = "";

    Node(String name, int line) { this.name = name; this.line = line; }

    String get(String key) { return attrs.get(key); }
    boolean is(String key) { return "true".equalsIgnoreCase(attrs.get(key)); }
    List<Node> all(String child) { return children.stream().filter(c -> c.name.equals(child)).toList(); }
    Node first(String child) { return children.stream().filter(c -> c.name.equals(child)).findFirst().orElse(null); }

    static Node xml(String content) throws Exception {
        SAXParserFactory f = SAXParserFactory.newInstance();
        f.setNamespaceAware(true);
        Node root = new Node("#root", 1);
        f.newSAXParser().parse(new InputSource(new StringReader(content)), new DefaultHandler() {
            private final Deque<Node> stack = new ArrayDeque<>(List.of(root));
            private Locator locator;
            @Override public void setDocumentLocator(Locator l) { locator = l; }
            @Override public InputSource resolveEntity(String publicId, String systemId) { return new InputSource(new StringReader("")); }
            @Override public void startElement(String uri, String local, String q, Attributes a) {
                Node n = new Node(local, locator.getLineNumber());
                for (int i = 0; i < a.getLength(); i++) n.attrs.put(a.getLocalName(i), a.getValue(i));
                stack.peek().children.add(n);
                stack.push(n);
            }
            @Override public void characters(char[] c, int s, int l) { stack.peek().text += new String(c, s, l); }
            @Override public void endElement(String uri, String local, String q) { stack.pop(); }
            @Override public void error(SAXParseException e) { }
        });
        return root.first("databaseChangeLog");
    }

    static Node yaml(String content) {
        org.yaml.snakeyaml.nodes.Node doc = new Yaml(new LoaderOptions()).compose(new StringReader(content));
        Node root = new Node("#root", 1);
        fill(root, doc);
        Node log = root.first("databaseChangeLog");
        return log != null ? log : root.attrs.containsKey("databaseChangeLog") ? new Node("databaseChangeLog", 1) : null;
    }

    private static void fill(Node into, org.yaml.snakeyaml.nodes.Node value) {
        if (value instanceof MappingNode m) {
            for (NodeTuple t : m.getValue()) {
                String key = ((ScalarNode) t.getKeyNode()).getValue();
                int line = t.getKeyNode().getStartMark().getLine() + 1;
                if (t.getValueNode() instanceof ScalarNode s) into.attrs.put(key, s.getValue());
                else if (key.equals("changes") || key.equals("columns")) fill(into, t.getValueNode());
                else { Node n = new Node(key, line); fill(n, t.getValueNode()); into.children.add(n); }
            }
        } else if (value instanceof SequenceNode s) {
            for (org.yaml.snakeyaml.nodes.Node item : s.getValue()) fill(into, item);
        }
    }
}
