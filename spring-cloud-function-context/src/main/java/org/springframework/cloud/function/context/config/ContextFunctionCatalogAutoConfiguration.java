/*
 * Copyright 2016-2022 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.springframework.cloud.function.context.config;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.SerializableString;
import com.fasterxml.jackson.core.util.JsonParserDelegate;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.DeserializationConfig;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.deser.BeanDeserializerModifier;
import com.fasterxml.jackson.databind.deser.std.DelegatingDeserializer;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.type.CollectionType;
import com.google.gson.Gson;
import io.cloudevents.spring.messaging.CloudEventMessageConverter;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import org.springframework.beans.factory.BeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.function.cloudevent.CloudEventsFunctionInvocationHelper;
import org.springframework.cloud.function.context.DefaultMessageRoutingHandler;
import org.springframework.cloud.function.context.FunctionCatalog;
import org.springframework.cloud.function.context.FunctionProperties;
import org.springframework.cloud.function.context.FunctionRegistration;
import org.springframework.cloud.function.context.FunctionRegistry;
import org.springframework.cloud.function.context.MessageRoutingCallback;
import org.springframework.cloud.function.context.catalog.BeanFactoryAwareFunctionRegistry;
import org.springframework.cloud.function.context.catalog.FunctionTypeUtils;
import org.springframework.cloud.function.core.FunctionInvocationHelper;
import org.springframework.cloud.function.json.GsonMapper;
import org.springframework.cloud.function.json.JacksonMapper;
import org.springframework.cloud.function.json.JsonMapper;
import org.springframework.cloud.function.utils.PrimitiveTypesFromStringMessageConverter;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.expression.BeanFactoryResolver;
import org.springframework.core.ResolvableType;
import org.springframework.core.convert.converter.GenericConverter;
import org.springframework.core.convert.support.ConfigurableConversionService;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.lang.Nullable;
import org.springframework.messaging.Message;
import org.springframework.messaging.converter.ByteArrayMessageConverter;
import org.springframework.messaging.converter.CompositeMessageConverter;
import org.springframework.messaging.converter.MessageConverter;
import org.springframework.messaging.converter.StringMessageConverter;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

/**
 * @author Dave Syer
 * @author Mark Fisher
 * @author Oleg Zhurakousky
 * @author Artem Bilan
 * @author Anshul Mehra
 * @author Soby Chacko
 * @author Chris Bono
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnMissingBean(FunctionCatalog.class)
@EnableConfigurationProperties(FunctionProperties.class)
@AutoConfigureAfter(name = {"org.springframework.cloud.function.deployer.FunctionDeployerConfiguration"})
public class ContextFunctionCatalogAutoConfiguration {

	/**
	 * Name of the property that sets the maximum number of elements of a JSON array that the
	 * default Jackson mapper deserializes into a collection (a value of zero or less disables the limit).
	 */
	static final String MAX_COLLECTION_SIZE_PROPERTY = FunctionProperties.PREFIX + ".json.max-collection-size";

	static final int DEFAULT_MAX_COLLECTION_SIZE = 1000;

	/**
	 * The name of the property to specify desired JSON mapper. Available values are `jackson' and 'gson'.
	 */
	public static final String JSON_MAPPER_PROPERTY = "spring.cloud.function.preferred-json-mapper";

	@Bean
	public FunctionRegistry functionCatalog(List<MessageConverter> messageConverters, JsonMapper jsonMapper,
											ConfigurableApplicationContext context, @Nullable FunctionInvocationHelper<Message<?>> functionInvocationHelper) {
		ConfigurableConversionService conversionService = (ConfigurableConversionService) context.getBeanFactory().getConversionService();
		if (conversionService == null) {
			conversionService = new DefaultConversionService();
		}
		Map<String, GenericConverter> converters = context.getBeansOfType(GenericConverter.class);
		for (GenericConverter converter : converters.values()) {
			conversionService.addConverter(converter);
		}

		SmartCompositeMessageConverter messageConverter = null;
		List<MessageConverter> mcList = new ArrayList<>();

		if (!CollectionUtils.isEmpty(messageConverters)) {
			for (MessageConverter mc : messageConverters) {
				if (mc instanceof CompositeMessageConverter) {
					List<MessageConverter> conv = ((CompositeMessageConverter) mc).getConverters().stream().toList();
					mcList.addAll(conv);
				}
				else {
					mcList.add(mc);
				}
			}
		}

		mcList = mcList.stream()
			.filter(this::isConverterEligible)
			.collect(Collectors.toList());

		mcList.add(new JsonMessageConverter(jsonMapper));
		mcList.add(new ByteArrayMessageConverter());
		mcList.add(new StringMessageConverter());
		mcList.add(new PrimitiveTypesFromStringMessageConverter(conversionService));

		messageConverter = new SmartCompositeMessageConverter(mcList);
		if (functionInvocationHelper instanceof CloudEventsFunctionInvocationHelper) {
			((CloudEventsFunctionInvocationHelper) functionInvocationHelper).setMessageConverter(messageConverter);
		}
		FunctionProperties functionProperties = context.getBean(FunctionProperties.class);
		return new BeanFactoryAwareFunctionRegistry(conversionService, messageConverter, jsonMapper, functionProperties, functionInvocationHelper);
	}

	@SuppressWarnings({ "unchecked", "rawtypes" })
	@Bean(RoutingFunction.FUNCTION_NAME)
	public RoutingFunction functionRouter(FunctionCatalog functionCatalog, FunctionProperties functionProperties,
								BeanFactory beanFactory, @Nullable MessageRoutingCallback routingCallback,
								@Nullable DefaultMessageRoutingHandler defaultMessageRoutingHandler) {
		if (defaultMessageRoutingHandler != null) {
			FunctionRegistration functionRegistration = new FunctionRegistration(defaultMessageRoutingHandler, RoutingFunction.DEFAULT_ROUTE_HANDLER);
			functionRegistration.type(FunctionTypeUtils.consumerType(ResolvableType.forClassWithGenerics(Message.class, Object.class).getType()));
			((FunctionRegistry) functionCatalog).register(functionRegistration);
		}
		return new RoutingFunction(functionCatalog, functionProperties, new BeanFactoryResolver(beanFactory), routingCallback);
	}

	private boolean isConverterEligible(Object messageConverter) {
		String messageConverterName = messageConverter.getClass().getName();
		if (messageConverterName.startsWith("org.springframework.cloud.")) {
			return true;
		}
		return !messageConverterName.startsWith("org.springframework.");
	}

	@Configuration(proxyBeanMethods = false)
	@ConditionalOnClass(name = "io.cloudevents.spring.messaging.CloudEventMessageConverter")
	static class CloudEventsMessageConverterConfiguration {

		@Bean
		@ConditionalOnMissingBean
		public CloudEventMessageConverter cloudEventMessageConverter() {
			return new CloudEventMessageConverter();
		}
	}

	@ComponentScan(basePackages = "${spring.cloud.function.scan.packages:functions}",
			includeFilters = @Filter(type = FilterType.ASSIGNABLE_TYPE, classes = { Supplier.class, Function.class, Consumer.class }),
			excludeFilters = @Filter(type = FilterType.ANNOTATION, classes = { Configuration.class, Component.class}))
	@Configuration(proxyBeanMethods = false)
	@ConditionalOnProperty(prefix = "spring.cloud.function.scan", name = "enabled", havingValue = "true", matchIfMissing = true)
	protected static class PlainFunctionScanConfiguration {

	}

	@Configuration(proxyBeanMethods = false)
	public static class JsonMapperConfiguration {

		private static final Log logger = LogFactory.getLog(JsonMapperConfiguration.class);

		@Bean
		public JsonMapper jsonMapper(ApplicationContext context) {
			String preferredMapper = context.getEnvironment().getProperty(JSON_MAPPER_PROPERTY);
			if (StringUtils.hasText(preferredMapper)) {
				if ("gson".equals(preferredMapper) && ClassUtils.isPresent("com.google.gson.Gson", null)) {
					return gson(context);
				}
				else if ("jackson".equals(preferredMapper) && ClassUtils.isPresent("com.fasterxml.jackson.databind.ObjectMapper", null)) {
					return jackson(context);
				}
			}
			else {
				if (ClassUtils.isPresent("com.fasterxml.jackson.databind.ObjectMapper", null)) {
					return jackson(context);
				}
				else if (ClassUtils.isPresent("com.google.gson.Gson", null)) {
					return gson(context);
				}
			}
			throw new IllegalStateException("Failed to configure JsonMapper. Neither jackson nor gson are present on the claspath");
		}

		private JsonMapper gson(ApplicationContext context) {
			Gson gson;
			try {
				gson = context.getBean(Gson.class);
			}
			catch (Exception e) {
				gson = new Gson();
			}
			return new GsonMapper(gson);
		}

		private JsonMapper jackson(ApplicationContext context) {
			ObjectMapper mapper;
			try {
				mapper = copyOf(context.getBean(ObjectMapper.class));
			}
			catch (Exception e) {
				mapper = new ObjectMapper();
				mapper.configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false);
			}

			int maxCollectionSize = context.getEnvironment().getProperty(MAX_COLLECTION_SIZE_PROPERTY, Integer.class,
					DEFAULT_MAX_COLLECTION_SIZE);
			mapper.registerModule(new CollectionLimitModule(maxCollectionSize));
			return new JacksonMapper(mapper);
		}

		/**
		 * Copies the application's {@link ObjectMapper} so that the collection size limit applies to
		 * the function {@link JsonMapper} only and not to the rest of the application's Jackson usage.
		 * A mapper that can not be copied is used (and limited) as is.
		 */
		private static ObjectMapper copyOf(ObjectMapper mapper) {
			try {
				return mapper.copy();
			}
			catch (RuntimeException e) {
				logger.warn("Failed to copy " + mapper.getClass().getName() + ", the limit set by '"
						+ MAX_COLLECTION_SIZE_PROPERTY + "' is applied to it directly", e);
				return mapper;
			}
		}
	}

	/**
	 * Wraps the deserializer that Jackson selected for a collection type (so the requested
	 * collection type and any custom deserializer are preserved) and rejects JSON arrays with more
	 * elements than the configured maximum.
	 */
	static class LimitedCollectionDeserializer extends DelegatingDeserializer {

		private final int maxItems;

		LimitedCollectionDeserializer(JsonDeserializer<?> delegate, int maxItems) {
			super(delegate);
			this.maxItems = maxItems;
		}

		@Override
		protected JsonDeserializer<?> newDelegatingInstance(JsonDeserializer<?> newDelegatee) {
			return new LimitedCollectionDeserializer(newDelegatee, this.maxItems);
		}

		@Override
		public Object deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
			return getDelegatee().deserialize(limited(p), ctxt);
		}

		@Override
		@SuppressWarnings("unchecked")
		public Object deserialize(JsonParser p, DeserializationContext ctxt, Object intoValue)
				throws IOException {
			return ((JsonDeserializer<Object>) getDelegatee()).deserialize(limited(p), ctxt, intoValue);
		}

		private JsonParser limited(JsonParser p) {
			return this.maxItems > 0 && p.currentToken() == JsonToken.START_ARRAY
					? new ItemCountingParser(p, this.maxItems) : p;
		}

	}

	/**
	 * Counts the elements of the array the parser is positioned at, without buffering them.
	 */
	private static final class ItemCountingParser extends JsonParserDelegate {

		private final int maxItems;

		private int depth = 1;

		private int count;

		ItemCountingParser(JsonParser delegate, int maxItems) {
			super(delegate);
			this.maxItems = maxItems;
		}

		@Override
		public JsonToken nextToken() throws IOException {
			return track(super.nextToken());
		}

		@Override
		public JsonToken nextValue() throws IOException {
			return track(super.nextValue());
		}

		// The methods below also advance the parser. They are implemented in terms of
		// nextToken() so that every token is counted exactly once.

		@Override
		public String nextFieldName() throws IOException {
			return (nextToken() == JsonToken.FIELD_NAME) ? currentName() : null;
		}

		@Override
		public boolean nextFieldName(SerializableString str) throws IOException {
			return (nextToken() == JsonToken.FIELD_NAME) && str.getValue().equals(currentName());
		}

		@Override
		public String nextTextValue() throws IOException {
			return (nextToken() == JsonToken.VALUE_STRING) ? getText() : null;
		}

		@Override
		public int nextIntValue(int defaultValue) throws IOException {
			return (nextToken() == JsonToken.VALUE_NUMBER_INT) ? getIntValue() : defaultValue;
		}

		@Override
		public long nextLongValue(long defaultValue) throws IOException {
			return (nextToken() == JsonToken.VALUE_NUMBER_INT) ? getLongValue() : defaultValue;
		}

		@Override
		public Boolean nextBooleanValue() throws IOException {
			JsonToken token = nextToken();
			if (token == JsonToken.VALUE_TRUE) {
				return Boolean.TRUE;
			}
			if (token == JsonToken.VALUE_FALSE) {
				return Boolean.FALSE;
			}
			return null;
		}

		@Override
		public JsonParser skipChildren() throws IOException {
			if (currentToken() != null && currentToken().isStructStart()) {
				super.skipChildren();
				this.depth--;
			}
			return this;
		}

		private JsonToken track(JsonToken token) throws JsonMappingException {
			if (token == null || token == JsonToken.FIELD_NAME) {
				return token;
			}
			if (token.isStructEnd()) {
				this.depth--;
				return token;
			}
			if (this.depth == 1 && ++this.count > this.maxItems) {
				throw JsonMappingException.from(delegate(),
						"Collection size exceeds the limit of " + this.maxItems + " elements (configurable with '"
								+ MAX_COLLECTION_SIZE_PROPERTY + "')");
			}
			if (token.isStructStart()) {
				this.depth++;
			}
			return token;
		}

	}

	static class CollectionLimitModule extends SimpleModule {

		private final int maxItems;

		CollectionLimitModule(int maxItems) {
			this.maxItems = maxItems;
		}

		@Override
		public void setupModule(SetupContext context) {
			super.setupModule(context);
			context.addBeanDeserializerModifier(new BeanDeserializerModifier() {
				@Override
				public JsonDeserializer<?> modifyCollectionDeserializer(DeserializationConfig config,
						CollectionType type, BeanDescription beanDesc, JsonDeserializer<?> deserializer) {
					return new LimitedCollectionDeserializer(deserializer, CollectionLimitModule.this.maxItems);
				}
			});
		}

	}
}
