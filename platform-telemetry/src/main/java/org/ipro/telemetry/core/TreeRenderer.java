package org.ipro.telemetry.core;

import java.util.Locale;
import org.ipro.telemetry.api.OperationDetails.Node;

/** Человекочитаемое текстовое представление дерева фреймов для лога/UI. */
public final class TreeRenderer {

    private TreeRenderer() {
    }

    public static String render(Operation operation) {
        StringBuilder sb = new StringBuilder();
        renderNode(sb, OperationDetailsCalculator.calculate(operation).root(), 0);
        return sb.toString();
    }

    private static void renderNode(StringBuilder sb, Node node, int depth) {
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
        sb.append(depth == 0 ? "OP " : "").append(node.name())
          .append(": ")
          .append(String.format(Locale.ROOT, "%.2f", node.durationMs()))
          .append(" ms");
        if (node.sql().count() != null && node.sql().count() > 0) {
            sb.append(" [").append(node.sql().count()).append(" sql, ")
              .append(String.format(Locale.ROOT, "%.2f", node.sql().totalMs()))
              .append(" ms]");
        }
        if (node.failed()) {
            sb.append(" [FAILED]");
        }
        sb.append("; self=").append(node.selfMs() == null ? "unknown"
                : String.format(Locale.ROOT, "%.2f", node.selfMs()));
        if (!node.complete()) {
            sb.append(" [INCOMPLETE ").append(node.limitations()).append(']');
        }
        sb.append('\n');
        for (Node child : node.children()) {
            renderNode(sb, child, depth + 1);
        }
    }
}
