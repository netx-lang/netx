package pascal.netx.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import pascal.netx.util.lang.BuiltinComponent;

import java.util.stream.Stream;
import java.util.stream.StreamSupport;

public final class NxonParseUtils {
    public static ArrayNode arrayOf(JsonNode node, String field) {
        return (ArrayNode) node.get(field);
    }

    public static Stream<JsonNode> streamOf(JsonNode node, String field) {
        var array = arrayOf(node, field);
        return StreamSupport.stream(array.spliterator(), false);
    }

    public static int syncStage(JsonNode node) {
        var stage = node.path("attribute").path(BuiltinComponent.SYNC_STAGE_ATTR);
        if (stage.isMissingNode()) {
            // NXON predating the stage attribute always used two flip-flops.
            return 2;
        }
        int count = Integer.parseInt(stage.asText());
        if (count < 2) {
            throw new IllegalArgumentException("SYNC stage must be at least 2");
        }
        return count;
    }

    public static String quote(String str) {
        return "\"" + str + "\"";
    }
}
