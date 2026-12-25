package io.github.rustlanglatam.grpcgateway;

import com.google.api.AnnotationsProto;
import com.google.api.HttpRule;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.MethodOptions;
import com.google.protobuf.Descriptors.DescriptorValidationException;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.Descriptors.MethodDescriptor;
import com.google.protobuf.ExtensionRegistry;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Descriptor loading and {@code google.api.http} option extraction. */
final class DescriptorSets {

  private static final ExtensionRegistry REGISTRY = ExtensionRegistry.newInstance();

  /** Files shipped as generated Java classes; reused so well-known types keep a single identity. */
  private static final Map<String, FileDescriptor> KNOWN = new HashMap<>();

  static {
    AnnotationsProto.registerAllExtensions(REGISTRY);
    List<FileDescriptor> roots = List.of(
        AnnotationsProto.getDescriptor(),
        com.google.api.HttpBodyProto.getDescriptor(),
        com.google.api.FieldBehaviorProto.getDescriptor(),
        com.google.api.ResourceProto.getDescriptor(),
        com.google.api.ClientProto.getDescriptor(),
        com.google.rpc.ErrorDetailsProto.getDescriptor(),
        com.google.rpc.StatusProto.getDescriptor(),
        com.google.rpc.CodeProto.getDescriptor(),
        com.google.protobuf.AnyProto.getDescriptor(),
        com.google.protobuf.ApiProto.getDescriptor(),
        com.google.protobuf.DescriptorProtos.getDescriptor(),
        com.google.protobuf.DurationProto.getDescriptor(),
        com.google.protobuf.EmptyProto.getDescriptor(),
        com.google.protobuf.FieldMaskProto.getDescriptor(),
        com.google.protobuf.SourceContextProto.getDescriptor(),
        com.google.protobuf.StructProto.getDescriptor(),
        com.google.protobuf.TimestampProto.getDescriptor(),
        com.google.protobuf.TypeProto.getDescriptor(),
        com.google.protobuf.WrappersProto.getDescriptor());
    closure(roots).forEach(f -> KNOWN.put(f.getName(), f));
  }

  private DescriptorSets() {}

  /** The method's {@code google.api.http} rule, or {@code null}. */
  static HttpRule httpRule(MethodDescriptor m) {
    MethodOptions options = m.getOptions();
    if (options.hasExtension(AnnotationsProto.http)) {
      return options.getExtension(AnnotationsProto.http);
    }
    try {
      // Options built without the extension registered keep it as an unknown field.
      MethodOptions reparsed = MethodOptions.parseFrom(options.toByteString(), REGISTRY);
      return reparsed.hasExtension(AnnotationsProto.http) ? reparsed.getExtension(AnnotationsProto.http) : null;
    } catch (InvalidProtocolBufferException e) {
      throw new IllegalArgumentException("unreadable options on " + m.getFullName(), e);
    }
  }

  /** Builds every file of a serialized {@code FileDescriptorSet}, in set order. */
  static List<FileDescriptor> load(byte[] bytes) {
    FileDescriptorSet set;
    try {
      set = FileDescriptorSet.parseFrom(bytes, REGISTRY);
    } catch (InvalidProtocolBufferException e) {
      throw new IllegalArgumentException("not a FileDescriptorSet", e);
    }
    Map<String, FileDescriptorProto> protos = new LinkedHashMap<>();
    set.getFileList().forEach(p -> protos.put(p.getName(), p));
    Map<String, FileDescriptor> built = new HashMap<>(KNOWN);
    List<FileDescriptor> out = new ArrayList<>();
    for (String name : protos.keySet()) {
      out.add(build(name, protos, built));
    }
    return out;
  }

  private static FileDescriptor build(String name, Map<String, FileDescriptorProto> protos, Map<String, FileDescriptor> built) {
    FileDescriptor existing = built.get(name);
    if (existing != null) {
      return existing;
    }
    FileDescriptorProto proto = protos.get(name);
    if (proto == null) {
      throw new IllegalArgumentException("descriptor set is missing '" + name + "' (generate it with --include_imports)");
    }
    FileDescriptor[] deps = proto.getDependencyList().stream()
        .map(d -> build(d, protos, built))
        .toArray(FileDescriptor[]::new);
    try {
      FileDescriptor fd = FileDescriptor.buildFrom(proto, deps);
      built.put(name, fd);
      return fd;
    } catch (DescriptorValidationException e) {
      throw new IllegalArgumentException("invalid descriptor '" + name + "': " + e.getMessage(), e);
    }
  }

  /** The files and all their transitive dependencies. */
  static Set<FileDescriptor> closure(Collection<FileDescriptor> roots) {
    Set<FileDescriptor> out = new LinkedHashSet<>();
    List<FileDescriptor> todo = new ArrayList<>(roots);
    while (!todo.isEmpty()) {
      FileDescriptor f = todo.remove(todo.size() - 1);
      if (out.add(f)) {
        todo.addAll(f.getDependencies());
      }
    }
    return out;
  }
}
