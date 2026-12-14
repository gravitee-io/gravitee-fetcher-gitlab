/*
 * Copyright © 2015 The Gravitee team (http://gravitee.io)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.gravitee.fetcher.gitlab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import io.gravitee.common.http.HttpStatusCode;
import io.gravitee.common.utils.UUID;
import io.gravitee.fetcher.api.FetcherConfiguration;
import io.gravitee.fetcher.api.FetcherException;
import io.gravitee.fetcher.api.FilesFetcher;
import io.gravitee.fetcher.api.Resource;
import io.gravitee.node.api.Node;
import io.gravitee.node.api.utils.NodeUtils;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.*;
import io.vertx.core.net.ProxyOptions;
import io.vertx.core.net.ProxyType;
import java.io.ByteArrayInputStream;
import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLEncoder;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.support.CronExpression;

/**
 * @author David BRASSELY (david.brassely at graviteesource.com)
 * @author Nicolas GERAUD (nicolas.geraud at graviteesource.com)
 * @author GraviteeSource Team
 */
public class GitlabFetcher implements FilesFetcher {

    private static final Logger logger = LoggerFactory.getLogger(GitlabFetcher.class);

    private static final String HTTPS_SCHEME = "https";

    private GitlabFetcherConfiguration gitlabFetcherConfiguration;

    @Autowired
    private Vertx vertx;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private Node node;

    @Value("${httpClient.timeout:10000}")
    private int httpClientTimeout;

    @Value("${httpClient.proxy.type:HTTP}")
    private String httpClientProxyType;

    @Value("${httpClient.proxy.http.host:#{systemProperties['http.proxyHost'] ?: 'localhost'}}")
    private String httpClientProxyHttpHost;

    @Value("${httpClient.proxy.http.port:#{systemProperties['http.proxyPort'] ?: 3128}}")
    private int httpClientProxyHttpPort;

    @Value("${httpClient.proxy.http.username:#{null}}")
    private String httpClientProxyHttpUsername;

    @Value("${httpClient.proxy.http.password:#{null}}")
    private String httpClientProxyHttpPassword;

    @Value("${httpClient.proxy.https.host:#{systemProperties['https.proxyHost'] ?: 'localhost'}}")
    private String httpClientProxyHttpsHost;

    @Value("${httpClient.proxy.https.port:#{systemProperties['https.proxyPort'] ?: 3128}}")
    private int httpClientProxyHttpsPort;

    @Value("${httpClient.proxy.https.username:#{null}}")
    private String httpClientProxyHttpsUsername;

    @Value("${httpClient.proxy.https.password:#{null}}")
    private String httpClientProxyHttpsPassword;

    public GitlabFetcher(GitlabFetcherConfiguration gitlabFetcherConfiguration) {
        this.gitlabFetcherConfiguration = gitlabFetcherConfiguration;
    }

    @Override
    public FetcherConfiguration getConfiguration() {
        return this.gitlabFetcherConfiguration;
    }

    @Override
    public Resource fetch() throws FetcherException {
        checkRequiredFields(true);
        JsonNode jsonNode = this.request(getFetchUrl());

        final Resource resource = new Resource();
        if (jsonNode != null) {
            final Map<String, Object> metadata = mapper.convertValue(jsonNode, Map.class);
            final Object content = metadata.remove("content");
            if (content != null) {
                byte[] decodedContent = Base64.getDecoder().decode(String.valueOf(content));
                resource.setContent(new ByteArrayInputStream(decodedContent));
            }
            metadata.put(EDIT_URL_PROPERTY_KEY, buildEditUrl());
            metadata.put(PROVIDER_NAME_PROPERTY_KEY, "GitLab");
            resource.setMetadata(metadata);
        }
        return resource;
    }

    @Override
    public String[] files() throws FetcherException {
        checkRequiredFields(false);
        if ((gitlabFetcherConfiguration.getFilepath() == null || gitlabFetcherConfiguration.getFilepath().isEmpty())) {
            gitlabFetcherConfiguration.setFilepath("/");
        }
        JsonNode jsonNode = this.request(getTreeUrl());
        List<String> result = new ArrayList<>();
        if (jsonNode != null && jsonNode.isArray()) {
            ArrayNode tree = (ArrayNode) jsonNode;
            Iterator<JsonNode> elements = tree.elements();
            while (elements.hasNext()) {
                JsonNode elt = elements.next();
                String type = elt.get("type").asText();
                String path = elt.get("path").asText();
                if ("blob".equals(type)) {
                    result.add("/" + path);
                }
            }
        }
        return result.toArray(new String[0]);
    }

    private String buildEditUrl() throws FetcherException {
        checkRequiredFields(true);
        final String gitlabUrl = gitlabFetcherConfiguration.getGitlabUrl().replace("api/", "");
        return (
            gitlabUrl.substring(0, gitlabUrl.lastIndexOf('/')) +
            '/' +
            gitlabFetcherConfiguration.getNamespace() +
            '/' +
            gitlabFetcherConfiguration.getProject() +
            "/edit/" +
            (gitlabFetcherConfiguration.getBranchOrTag() == null ? "master" : gitlabFetcherConfiguration.getBranchOrTag()) +
            '/' +
            gitlabFetcherConfiguration.getFilepath()
        );
    }

    private void checkRequiredFields(boolean checkFilepath) throws FetcherException {
        if (
            gitlabFetcherConfiguration.getBranchOrTag() == null ||
            gitlabFetcherConfiguration.getBranchOrTag().isEmpty() ||
            gitlabFetcherConfiguration.getGitlabUrl() == null ||
            gitlabFetcherConfiguration.getGitlabUrl().isEmpty() ||
            (checkFilepath && (gitlabFetcherConfiguration.getFilepath() == null || gitlabFetcherConfiguration.getFilepath().isEmpty())) ||
            gitlabFetcherConfiguration.getNamespace() == null ||
            gitlabFetcherConfiguration.getNamespace().isEmpty() ||
            gitlabFetcherConfiguration.getProject() == null ||
            gitlabFetcherConfiguration.getProject().isEmpty() ||
            (gitlabFetcherConfiguration.isAutoFetch() &&
                (gitlabFetcherConfiguration.getFetchCron() == null || gitlabFetcherConfiguration.getFetchCron().isEmpty()))
        ) {
            throw new FetcherException("Some required configuration attributes are missing.", null);
        }

        if (gitlabFetcherConfiguration.isAutoFetch() && gitlabFetcherConfiguration.getFetchCron() != null) {
            try {
                CronExpression.parse(gitlabFetcherConfiguration.getFetchCron());
            } catch (IllegalArgumentException e) {
                throw new FetcherException("Cron expression is invalid", e);
            }
        }
    }

    private String getFetchUrl() throws FetcherException {
        String ref = ((gitlabFetcherConfiguration.getBranchOrTag() == null || gitlabFetcherConfiguration.getBranchOrTag().trim().isEmpty())
                ? "master"
                : gitlabFetcherConfiguration.getBranchOrTag().trim());

        try {
            String encodedProject = URLEncoder.encode(
                gitlabFetcherConfiguration.getNamespace().trim() + '/' + gitlabFetcherConfiguration.getProject().trim(),
                "UTF-8"
            );

            switch (gitlabFetcherConfiguration.getApiVersion()) {
                case V4:
                    String filepath = gitlabFetcherConfiguration.getFilepath().trim();
                    if (filepath.startsWith("/")) {
                        filepath = filepath.substring(1);
                    }
                    return (
                        gitlabFetcherConfiguration.getGitlabUrl().trim() +
                        "/projects/" +
                        encodedProject +
                        "/repository/files/" +
                        // URLEncoder targets query strings: in a path, GitLab reads '+' as a literal plus
                        URLEncoder.encode(filepath, "UTF-8").replace("+", "%20") +
                        "?ref=" +
                        ref
                    );
                default:
                    return (
                        gitlabFetcherConfiguration.getGitlabUrl().trim() +
                        "/projects/" +
                        encodedProject +
                        "/repository/files" +
                        "?file_path=" +
                        gitlabFetcherConfiguration.getFilepath().trim() +
                        "&ref=" +
                        ref
                    );
            }
        } catch (UnsupportedEncodingException e) {
            logger.error("Error thrown when trying to encode the url", e);
            throw new FetcherException("Error thrown when trying to encode the url", e);
        }
    }

    private String getTreeUrl() throws FetcherException {
        String ref = ((gitlabFetcherConfiguration.getBranchOrTag() == null || gitlabFetcherConfiguration.getBranchOrTag().trim().isEmpty())
                ? "master"
                : gitlabFetcherConfiguration.getBranchOrTag().trim());

        try {
            String encodedProject = URLEncoder.encode(
                gitlabFetcherConfiguration.getNamespace().trim() + '/' + gitlabFetcherConfiguration.getProject().trim(),
                "UTF-8"
            );
            String filepath = gitlabFetcherConfiguration.getFilepath().trim();

            if (filepath.startsWith("/")) {
                if (filepath.length() == 1) {
                    filepath = "";
                } else {
                    filepath = filepath.substring(1);
                }
            }

            return (
                gitlabFetcherConfiguration.getGitlabUrl().trim() +
                "/projects/" +
                encodedProject +
                "/repository/tree" +
                "?path=" +
                URLEncoder.encode(filepath, "UTF-8") +
                "&ref=" +
                ref +
                "&recursive=true" +
                "&per_page=100"
            );
        } catch (UnsupportedEncodingException e) {
            logger.error("Error thrown when trying to encode the url", e);
            throw new FetcherException("Error thrown when trying to encode the url", e);
        }
    }

    private JsonNode request(String url) throws FetcherException {
        try {
            Buffer buffer = fetchContent(url).get();
            if (buffer == null || buffer.length() == 0) {
                logger.warn("Something goes wrong, Gitlab responds with a status 200 but the content is empty.");
                return null;
            }

            return new ObjectMapper().readTree(buffer.getBytes());
        } catch (Exception ex) {
            logger.error(ex.getMessage(), ex);
            throw new FetcherException("Unable to fetch Gitlab content (" + ex.getMessage() + ")", ex);
        }
    }

    private CompletableFuture<Buffer> fetchContent(String url) throws Exception {
        Promise<Buffer> promise = Promise.promise();

        URI requestUri = URI.create(url);
        boolean ssl = HTTPS_SCHEME.equalsIgnoreCase(requestUri.getScheme());

        final HttpClientOptions options = new HttpClientOptions()
            .setSsl(ssl)
            .setTrustAll(true)
            .setMaxPoolSize(1)
            .setKeepAlive(false)
            .setTcpKeepAlive(false)
            .setConnectTimeout(httpClientTimeout);

        if (gitlabFetcherConfiguration.isUseSystemProxy()) {
            ProxyOptions proxyOptions = new ProxyOptions();
            proxyOptions.setType(ProxyType.valueOf(httpClientProxyType));
            if (HTTPS_SCHEME.equals(requestUri.getScheme())) {
                proxyOptions.setHost(httpClientProxyHttpsHost);
                proxyOptions.setPort(httpClientProxyHttpsPort);
                proxyOptions.setUsername(httpClientProxyHttpsUsername);
                proxyOptions.setPassword(httpClientProxyHttpsPassword);
            } else {
                proxyOptions.setHost(httpClientProxyHttpHost);
                proxyOptions.setPort(httpClientProxyHttpPort);
                proxyOptions.setUsername(httpClientProxyHttpUsername);
                proxyOptions.setPassword(httpClientProxyHttpPassword);
            }
            options.setProxyOptions(proxyOptions);
        }

        final HttpClient httpClient = vertx.createHttpClient(options);

        final int port = requestUri.getPort() != -1 ? requestUri.getPort() : (HTTPS_SCHEME.equals(requestUri.getScheme()) ? 443 : 80);

        try {
            String pathAndQuery = requestUri.getRawPath() + (requestUri.getRawQuery() != null ? "?" + requestUri.getRawQuery() : "");
            logger.debug("Fetching GitLab content from host: {}, URI: {}", requestUri.getHost(), pathAndQuery);
            final RequestOptions reqOptions = new RequestOptions()
                .setMethod(HttpMethod.GET)
                .setPort(port)
                .setHost(requestUri.getHost())
                .setURI(pathAndQuery)
                .putHeader(io.gravitee.common.http.HttpHeaders.USER_AGENT, NodeUtils.userAgent(node))
                .putHeader("X-Gravitee-Request-Id", UUID.toString(UUID.random()))
                .setTimeout(httpClientTimeout)
                // Follow redirect since Gitlab may return a 3xx status code
                .setFollowRedirects(true);

            if (gitlabFetcherConfiguration.getPrivateToken() != null && !gitlabFetcherConfiguration.getPrivateToken().trim().isEmpty()) {
                // Set GitLab token header
                reqOptions.putHeader("PRIVATE-TOKEN", gitlabFetcherConfiguration.getPrivateToken());
            }

            httpClient
                .request(reqOptions)
                .onFailure(
                    new Handler<Throwable>() {
                        @Override
                        public void handle(Throwable throwable) {
                            promise.fail(throwable);

                            // Close client
                            httpClient.close();
                        }
                    }
                )
                .onSuccess(
                    new Handler<HttpClientRequest>() {
                        @Override
                        public void handle(HttpClientRequest request) {
                            request.response(asyncResponse -> {
                                if (asyncResponse.failed()) {
                                    promise.fail(asyncResponse.cause());

                                    // Close client
                                    httpClient.close();
                                } else {
                                    HttpClientResponse response = asyncResponse.result();
                                    if (response.statusCode() == HttpStatusCode.OK_200) {
                                        response.bodyHandler(buffer -> {
                                            promise.complete(buffer);

                                            // Close client
                                            httpClient.close();
                                        });
                                    } else {
                                        promise.fail(
                                            new FetcherException(
                                                "Unable to fetch '" +
                                                    url +
                                                    "'. Status code: " +
                                                    response.statusCode() +
                                                    ". Message: " +
                                                    response.statusMessage(),
                                                null
                                            )
                                        );

                                        // Close client
                                        httpClient.close();
                                    }
                                }
                            });

                            request.exceptionHandler(throwable -> {
                                try {
                                    promise.fail(throwable);

                                    // Close client
                                    httpClient.close();
                                } catch (IllegalStateException ise) {
                                    // Do not take care about exception when closing client
                                }
                            });

                            request.end();
                        }
                    }
                );
        } catch (Exception ex) {
            logger.error("Unable to fetch content using HTTP", ex);
            promise.fail(ex);
        }

        return promise.future().toCompletionStage().toCompletableFuture();
    }
}
