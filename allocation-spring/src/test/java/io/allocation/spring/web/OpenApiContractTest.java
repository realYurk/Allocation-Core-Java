package io.allocation.spring.web;

import io.allocation.kernel.ErrorCode;
import io.allocation.kernel.service.RunRepository;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ValueConstants;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenApiContractTest {

    private final JsonNode contract = readContract();

    @Test
    void documentedOperationsMatchControllerMappings() {
        var paths = contract.path("paths");
        var documented = new HashSet<String>();
        var actual = new HashSet<String>();
        for (var path : paths.properties()) {
            for (var operation : path.getValue().properties()) {
                documented.add(operation.getKey() + " " + path.getKey());
            }
        }
        Class<AllocationController> controller = AllocationController.class;
        String prefix = controller.getAnnotation(RequestMapping.class).value()[0];
        for (Method method : controller.getDeclaredMethods()) {
            var get = method.getAnnotation(GetMapping.class);
            var post = method.getAnnotation(PostMapping.class);
            if (get != null) {
                String path = prefix + get.value()[0];
                actual.add("get " + path);
                assertOperation(method, paths.path(path).path("get"));
            }
            if (post != null) {
                String path = prefix + post.value()[0];
                actual.add("post " + path);
                assertOperation(method, paths.path(path).path("post"));
            }
        }
        assertEquals(actual, documented);
    }

    @Test
    void documentedSchemasMatchWireRecordFieldsAndTypes() {
        for (Class<?> dto : Api.class.getDeclaredClasses()) {
            JsonNode schema = schema(dto.getSimpleName());
            JsonNode properties = schema.path("properties");
            Set<String> fields = Arrays.stream(dto.getRecordComponents())
                    .map(RecordComponent::getName).collect(Collectors.toSet());
            assertEquals(fields, Set.copyOf(properties.propertyNames()), dto.getSimpleName());
            assertTrue(fields.containsAll(strings(schema.path("required"))), dto.getSimpleName());
            for (RecordComponent field : dto.getRecordComponents()) {
                assertFieldType(field.getGenericType(), properties.path(field.getName()),
                        dto.getSimpleName() + "." + field.getName());
            }
        }
        assertEquals(Arrays.stream(ErrorCode.values()).map(ErrorCode::code).collect(Collectors.toSet()),
                strings(schema("ErrorCode").path("enum")));
        assertEquals(Arrays.stream(RunRepository.Status.values()).map(Enum::name).collect(Collectors.toSet()),
                strings(schema("RunStatus").path("enum")));
        JsonNode result = contract.path("paths").path("/allocation/runs/{runId}/result").path("get");
        assertEquals(AllocationController.MAX_PAGE_SIZE, parameter(result, "query", "size")
                .at("/schema/maximum").intValue());
    }

    private void assertOperation(Method method, JsonNode operation) {
        assertEquals(method.getName(), operation.path("operationId").asString());
        var expectedParameters = new HashSet<String>();
        JsonNode requestBody = operation.path("requestBody");
        boolean hasBody = false;
        for (var parameter : method.getParameters()) {
            if (parameter.isAnnotationPresent(RequestBody.class)) {
                hasBody = true;
                assertEquals(parameter.getAnnotation(RequestBody.class).required(), requestBody.path("required").asBoolean());
                assertSchemaRef(parameter.getType(), requestBody.at("/content/application~1json/schema"));
            }
            if (parameter.isAnnotationPresent(PathVariable.class)) {
                String name = parameter.getAnnotation(PathVariable.class).value();
                expectedParameters.add("path " + name);
                assertTrue(parameter(operation, "path", name).path("required").asBoolean());
            }
            if (parameter.isAnnotationPresent(RequestParam.class)) {
                var query = parameter.getAnnotation(RequestParam.class);
                String name = query.name().isEmpty() ? parameter.getName() : query.name();
                expectedParameters.add("query " + name);
                JsonNode documented = parameter(operation, "query", name);
                if (!query.defaultValue().equals(ValueConstants.DEFAULT_NONE)) {
                    assertEquals(query.defaultValue(), documented.at("/schema/default").asString());
                }
                if (parameter.getType() == Map.class) {
                    assertEquals("form", documented.path("style").asString());
                    assertTrue(documented.path("explode").asBoolean());
                    assertFieldType(parameter.getParameterizedType(), documented.path("schema"), name);
                }
            }
        }
        assertEquals(hasBody, !requestBody.isMissingNode(), method.getName());
        var documentedParameters = new HashSet<String>();
        for (JsonNode parameter : operation.path("parameters")) {
            JsonNode resolved = resolve(parameter);
            assertTrue(documentedParameters.add(resolved.path("in").asString() + " " + resolved.path("name").asString()));
        }
        assertEquals(expectedParameters, documentedParameters, method.getName());

        var response = (ParameterizedType) method.getGenericReturnType();
        String status = "200";
        if (response.getRawType() == ResponseEntity.class) {
            assertEquals("submit", method.getName());
            response = (ParameterizedType) response.getActualTypeArguments()[0];
            status = "202";
        }
        JsonNode envelope = resolve(operation.at("/responses/" + status + "/content/application~1json/schema"));
        assertSchemaRef((Class<?>) response.getActualTypeArguments()[0],
                envelope.at("/allOf/1/properties/data"));
    }

    private void assertFieldType(Type javaType, JsonNode property, String field) {
        if (property.has("anyOf")) {
            property = StreamSupport.stream(property.path("anyOf").spliterator(), false)
                    .filter(branch -> !"null".equals(branch.path("type").asString())).findFirst().orElseThrow();
        }
        JsonNode resolved = resolve(property);
        Set<String> types = resolved.path("type").isArray()
                ? strings(resolved.path("type")) : Set.of(resolved.path("type").asString());
        if (javaType instanceof ParameterizedType parameterized) {
            if (parameterized.getRawType() == List.class) {
                assertTrue(types.contains("array"), field);
                assertFieldType(parameterized.getActualTypeArguments()[0], resolved.path("items"), field + "[]");
            } else {
                assertEquals(Map.class, parameterized.getRawType(), field);
                assertTrue(types.contains("object"), field);
                assertFieldType(parameterized.getActualTypeArguments()[1], resolved.path("additionalProperties"), field);
            }
            return;
        }
        Class<?> type = (Class<?>) javaType;
        if (type.isRecord()) {
            assertSchemaRef(type, property);
        } else if (type == String.class) {
            assertTrue(types.contains("string"), field);
        } else if (type == boolean.class || type == Boolean.class) {
            assertTrue(types.contains("boolean"), field);
        } else {
            assertTrue(types.contains("integer"), field);
            assertEquals(type == long.class || type == Long.class ? "int64" : "int32",
                    resolved.path("format").asString(), field);
        }
    }

    private JsonNode schema(String name) {
        return contract.at("/components/schemas/" + name);
    }

    private JsonNode resolve(JsonNode node) {
        if (node.has("$ref")) {
            String ref = node.path("$ref").asString();
            assertTrue(ref.startsWith("#/"), ref);
            node = contract.at(ref.substring(1));
            assertFalse(node.isMissingNode(), ref);
        }
        return node;
    }

    private JsonNode parameter(JsonNode operation, String location, String name) {
        for (JsonNode parameter : operation.path("parameters")) {
            JsonNode resolved = resolve(parameter);
            if (location.equals(resolved.path("in").asString()) && name.equals(resolved.path("name").asString())) {
                return resolved;
            }
        }
        throw new AssertionError("Undocumented " + location + " parameter " + name);
    }

    private static void assertSchemaRef(Class<?> type, JsonNode node) {
        assertEquals("#/components/schemas/" + type.getSimpleName(), node.path("$ref").asString());
    }

    private static Set<String> strings(JsonNode sequence) {
        return StreamSupport.stream(sequence.spliterator(), false).map(JsonNode::asString).collect(Collectors.toSet());
    }

    private static JsonNode readContract() {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        try (var file = Files.newBufferedReader(Path.of("..", "docs", "openapi.yaml"))) {
            return JsonMapper.builder().build().valueToTree(new Yaml(new SafeConstructor(options)).load(file));
        } catch (IOException e) {
            throw new IllegalStateException("Could not read docs/openapi.yaml", e);
        }
    }
}
