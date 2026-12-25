package io.github.rustlanglatam.grpcgateway;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Infers a {@code google.protobuf.FieldMask} from the fields present in a JSON PATCH body, as Go does. */
final class FieldMasks {

  static final String FIELD_MASK = "google.protobuf.FieldMask";

  private FieldMasks() {}

  /** Sorted field paths, in proto names, of every leaf present in {@code json}. */
  static List<String> fromJson(JsonElement json, Descriptor type) {
    List<String> paths = new ArrayList<>();
    collect(json, type, "", paths);
    paths.sort(null);
    return paths;
  }

  private static void collect(JsonElement node, Descriptor type, String path, List<String> paths) {
    if (!node.isJsonObject() || node.getAsJsonObject().isEmpty()) {
      if (!path.isEmpty()) {
        paths.add(path);
      }
      return;
    }
    if (type == null) {
      throw GatewayException.invalidArgument("JSON structure did not match request type", null);
    }
    for (Map.Entry<String, JsonElement> e : node.getAsJsonObject().entrySet()) {
      FieldDescriptor field = field(type, e.getKey());
      String child = path.isEmpty() ? field.getName() : path + "." + field.getName();
      String message = field.getJavaType() == FieldDescriptor.JavaType.MESSAGE ? field.getMessageType().getFullName() : "";
      if (message.equals("google.protobuf.Struct") || message.equals("google.protobuf.Value")) {
        blind(child, e.getValue(), paths);
      } else if (message.equals("google.protobuf.Any") && !field.isRepeated()) {
        if (!(e.getValue() instanceof JsonObject any) || !any.has("@type")) {
          throw GatewayException.invalidArgument("could not find field @type in " + e.getKey(), null);
        }
        paths.add(child);
      } else if (field.isRepeated()) { // lists and maps are replaced whole
        paths.add(child);
      } else {
        collect(e.getValue(), message.isEmpty() ? null : field.getMessageType(), child, paths);
      }
    }
  }

  /** Struct/Value have no schema: every nested key becomes a path. */
  private static void blind(String path, JsonElement node, List<String> paths) {
    if (!node.isJsonObject()) {
      paths.add(path);
      return;
    }
    node.getAsJsonObject().entrySet().forEach(e -> {
      if (e.getValue().isJsonObject()) {
        blind(path + "." + e.getKey(), e.getValue(), paths);
      } else {
        paths.add(path + "." + e.getKey());
      }
    });
  }

  private static FieldDescriptor field(Descriptor type, String key) {
    FieldDescriptor f = type.findFieldByName(key);
    if (f == null) {
      f = type.getFields().stream().filter(c -> c.getJsonName().equals(key)).findFirst().orElse(null);
    }
    if (f == null) {
      throw GatewayException.invalidArgument("could not find field \"" + key + "\" in " + type.getFullName(), null);
    }
    return f;
  }
}
