package com.bookfriend.gateway.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** OpenAPI contract metadata and security schemes for independent front-end consumers. */
@Configuration
public class OpenApiConfig {

    public static final String BEARER_JWT = "bearerAuth";
    public static final String SERVICE_TOKEN = "serviceToken";

    @Bean
    public OpenAPI bookfriendOpenApi(GatewayProperties properties) {
        return new OpenAPI()
                .info(new Info()
                        .title("BookFriend Gateway API")
                        .version(properties.getVersion())
                        .description("BookFriend 订阅接入网关：读者 API（/api/**）、运营 API（/api/ops/**）、"
                                + "OpenAI 兼容网关（/v1/**）与支付回调（/api/webhooks/payment/**）。"
                                + "错误统一使用 {\"error\":{\"code\",\"message\",\"traceId\"}} 信封；"
                                + "/v1/** 使用 OpenAI 兼容错误信封。"))
                .components(new Components()
                        .addSecuritySchemes(
                                BEARER_JWT,
                                new SecurityScheme()
                                        .type(SecurityScheme.Type.HTTP)
                                        .scheme("bearer")
                                        .bearerFormat("JWT")
                                        .description("读者/运营 Access JWT（/api/** 仅接受此凭据）"))
                        .addSecuritySchemes(
                                SERVICE_TOKEN,
                                new SecurityScheme()
                                        .type(SecurityScheme.Type.APIKEY)
                                        .in(SecurityScheme.In.HEADER)
                                        .name("Authorization")
                                        .description("服务令牌 sk-bf-*（仅 /v1/** 可用，请求头格式：Bearer sk-bf-...）")))
                .addSecurityItem(new SecurityRequirement().addList(BEARER_JWT));
    }
}
