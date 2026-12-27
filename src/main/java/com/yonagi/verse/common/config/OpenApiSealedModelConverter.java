package com.yonagi.verse.common.config;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverter;
import io.swagger.v3.core.converter.ModelConverterContext;
import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.ComposedSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Verse 专属 OpenAPI Schema 模型转换器：
 * <ol>
 *   <li>为 Java 21 {@code sealed interface} 自动生成 {@code oneOf} 多态 Schema；</li>
 *   <li>为采用 {@code @JsonSetter(JsonNode)} 做严格类型反序列化的补丁 DTO，按真实字段声明类型还原精确 JSON 类型。</li>
 * </ol>
 */
public class OpenApiSealedModelConverter implements ModelConverter {

    private static final String VERSE_PACKAGE_PREFIX = "com.yonagi.verse.";

    @Override
    @SuppressWarnings({"rawtypes", "unchecked"})
    public Schema<?> resolve(AnnotatedType type, ModelConverterContext context, Iterator<ModelConverter> chain) {
        Class<?> rawClass = extractRawClass(type);
        if (rawClass != null
                && rawClass.isInterface()
                && rawClass.isSealed()
                && rawClass.getName().startsWith(VERSE_PACKAGE_PREFIX)) {
            Class<?>[] permitted = rawClass.getPermittedSubclasses();
            if (permitted != null && permitted.length > 0) {
                List<Schema> oneOfSchemas = new ArrayList<>(permitted.length);
                for (Class<?> subType : permitted) {
                    Schema<?> resolved = context.resolve(new AnnotatedType(subType).resolveAsRef(true));
                    if (resolved != null) {
                        oneOfSchemas.add(resolved);
                    }
                }
                if (!oneOfSchemas.isEmpty()) {
                    ComposedSchema composed = new ComposedSchema();
                    composed.setName(rawClass.getSimpleName());
                    composed.setOneOf(oneOfSchemas);
                    return composed;
                }
            }
        }

        Schema<?> resolved = chain.hasNext() ? chain.next().resolve(type, context, chain) : null;
        if (resolved != null && rawClass != null && rawClass.getName().startsWith(VERSE_PACKAGE_PREFIX)) {
            refineJsonNodeSetterProperties(rawClass, resolved, context);
        }
        return resolved;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void refineJsonNodeSetterProperties(Class<?> rawClass, Schema<?> resolved, ModelConverterContext context) {
        Schema<?> target = resolveUnderlyingSchema(resolved, context);
        if (target == null || target.getProperties() == null || target.getProperties().isEmpty()) {
            return;
        }
        Map<String, Schema> properties = new LinkedHashMap<>(target.getProperties());
        boolean changed = false;
        for (Map.Entry<String, Schema> entry : properties.entrySet()) {
            String propName = entry.getKey();
            Schema<?> propSchema = entry.getValue();
            if (!hasJsonNodeSetter(rawClass, propName)) {
                continue;
            }
            Field declared = findField(rawClass, propName);
            if (declared == null) {
                continue;
            }
            Schema<?> replacement = buildSchemaFromField(declared, propSchema);
            if (replacement != null) {
                entry.setValue(replacement);
                changed = true;
            }
        }
        if (changed) {
            target.setProperties(properties);
        }
    }

    private Schema<?> resolveUnderlyingSchema(Schema<?> schema, ModelConverterContext context) {
        if (schema.getProperties() != null && !schema.getProperties().isEmpty()) {
            return schema;
        }
        String ref = schema.get$ref();
        if (ref == null || !ref.startsWith("#/components/schemas/")) {
            return schema;
        }
        String name = ref.substring("#/components/schemas/".length());
        Map<String, Schema> defined = context.getDefinedModels();
        return defined != null ? defined.get(name) : null;
    }

    private boolean hasJsonNodeSetter(Class<?> clazz, String propertyName) {
        if (propertyName == null || propertyName.isEmpty()) {
            return false;
        }
        String expectedMethod = "set"
                + propertyName.substring(0, 1).toUpperCase(Locale.ROOT)
                + propertyName.substring(1);
        for (Method method : clazz.getMethods()) {
            if (method.getParameterCount() != 1
                    || !JsonNode.class.isAssignableFrom(method.getParameterTypes()[0])) {
                continue;
            }
            JsonSetter setter = method.getAnnotation(JsonSetter.class);
            if (setter == null) {
                continue;
            }
            String explicitName = setter.value();
            if (propertyName.equals(explicitName)
                    || (explicitName.isEmpty() && expectedMethod.equals(method.getName()))) {
                return true;
            }
        }
        return false;
    }

    private Field findField(Class<?> clazz, String propertyName) {
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            try {
                return current.getDeclaredField(propertyName);
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        return null;
    }

    private Schema<?> buildSchemaFromField(Field field, Schema<?> existing) {
        Class<?> fieldType = field.getType();
        Schema<?> target = null;
        if (Boolean.class.equals(fieldType) || boolean.class.equals(fieldType)) {
            target = new Schema<Boolean>().type("boolean");
        } else if (String.class.equals(fieldType)) {
            target = new StringSchema();
        } else if (Integer.class.equals(fieldType) || int.class.equals(fieldType)) {
            target = new Schema<Integer>().type("integer").format("int32");
        } else if (Long.class.equals(fieldType) || long.class.equals(fieldType)) {
            target = new Schema<Long>().type("integer").format("int64");
        } else if (Collection.class.isAssignableFrom(fieldType)) {
            ArraySchema arraySchema = new ArraySchema();
            Type genericType = field.getGenericType();
            if (genericType instanceof ParameterizedType pt
                    && pt.getActualTypeArguments().length == 1
                    && String.class.equals(pt.getActualTypeArguments()[0])) {
                arraySchema.setItems(new StringSchema());
            } else {
                arraySchema.setItems(new Schema<>());
            }
            target = arraySchema;
        }
        if (target != null && existing != null) {
            target.setName(existing.getName());
            target.setDescription(existing.getDescription());
            target.setNullable(existing.getNullable());
            target.setExample(existing.getExample());
        }
        return target;
    }

    private Class<?> extractRawClass(AnnotatedType type) {
        if (type == null) {
            return null;
        }
        Type rawType = type.getType();
        if (rawType instanceof Class<?> clazz) {
            return clazz;
        }
        if (rawType instanceof JavaType javaType) {
            return javaType.getRawClass();
        }
        return null;
    }
}
