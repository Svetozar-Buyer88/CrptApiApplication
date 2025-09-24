import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CrptApi {

    private static final Logger logger = LoggerFactory.getLogger(CrptApi.class);
    private final long intervalMillis;
    private final int requestLimit;
    private final Queue<Long> requestTimestamps = new LinkedList<>();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final String apiUrl;
    private String authToken;
    private long tokenExpirationTime;

    /**
     * Создаёт потокобезопасный клиент API Честного Знака с ограничением запросов.
     *
     * @param timeUnit     Единица времени для интервала ограничения.
     * @param requestLimit Максимальное количество запросов за интервал.
     * @param baseUrl      Базовый URL API.
     * @param productGroup Код группы товаров.
     */
    public CrptApi(TimeUnit timeUnit, int requestLimit, String baseUrl, String productGroup) {
        if (requestLimit <= 0) {
            throw new IllegalArgumentException("Лимит запросов должен быть положительным");
        }
        this.intervalMillis = timeUnit.toMillis(1);
        this.requestLimit = requestLimit;
        this.apiUrl = baseUrl + "/lk/documents/create?pg=" + productGroup;
    }

    /**
     * Создаёт документ для ввода товаров в оборот.
     *
     * @param document      Объект документа (IntroductionDocument).
     * @param signature     Подпись документа.
     * @param type          Тип документа (например, LP_INTRODUCE_GOODS).
     * @param documentFormat Формат документа (например, MANUAL).
     * @throws Exception Если запрос к API завершается ошибкой или превышен лимит.
     */
    public synchronized void createIntroductionDocument(IntroductionDocument document, String signature, String type, String documentFormat) throws Exception {
        long currentTime = System.currentTimeMillis();

        // Ограничение запросов
        while (!requestTimestamps.isEmpty() && currentTime - requestTimestamps.peek() >= intervalMillis) {
            requestTimestamps.poll();
        }
        while (requestTimestamps.size() >= requestLimit) {
            long sleepTime = intervalMillis - (currentTime - requestTimestamps.peek());
            if (sleepTime > 0) {
                logger.debug("Достигнут лимит запросов, ожидание {} мс", sleepTime);
                wait(sleepTime);
            }
            currentTime = System.currentTimeMillis();
            while (!requestTimestamps.isEmpty() && currentTime - requestTimestamps.peek() >= intervalMillis) {
                requestTimestamps.poll();
            }
        }

        // Получение токена
        String token = getValidAuthToken();

        // Валидация и сериализация документа
        document.validate();
        String documentJson = objectMapper.writeValueAsString(document);
        DocumentRequestBody requestBody = new DocumentRequestBody(documentFormat, type,
                Base64.getEncoder().encodeToString(documentJson.getBytes(StandardCharsets.UTF_8)),
                signature);
        String requestJson = objectMapper.writeValueAsString(requestBody);

        // Формирование и отправка HTTP-запроса
        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json,application/octet-stream")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(requestJson))
                .build();

        HttpResponse<String> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString());
        String responseBody = response.body();

        if (response.statusCode() != 200 && response.statusCode() != 201) {
            String errorCode = objectMapper.readTree(responseBody).get("code") != null ?
                    objectMapper.readTree(responseBody).get("code").asText() : "UNKNOWN";
            ApiErrorCode apiError = ApiErrorCode.fromCode(errorCode);
            String errorMsg = apiError != null ? apiError.description : responseBody;
            logger.error("Ошибка API: код {}, сообщение: {}", errorCode, errorMsg);
            throw new Exception("Ошибка API: код " + errorCode + " - " + errorMsg);
        }

        String documentStatus = objectMapper.readTree(responseBody).get("doc_status") != null ?
                objectMapper.readTree(responseBody).get("doc_status").asText() : "UNKNOWN";
        logger.info("Документ создан, статус: {}", documentStatus);
        requestTimestamps.add(currentTime);
    }

    private String getValidAuthToken() throws Exception {
        if (authToken == null || System.currentTimeMillis() >= tokenExpirationTime) {
            refreshAuthToken();
        }
        return authToken;
    }

    private void refreshAuthToken() throws Exception {
        logger.info("Обновление аутентификационного токена");
        // Предполагается, что подпись реализуется через внешнюю библиотеку (например, BouncyCastle)
        HttpResponse<String> keyResponse = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("https://ismp.crpt.ru/api/v3/auth/cert/key"))
                        .header("Accept", "application/json")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        if (keyResponse.statusCode() != 200) {
            throw new Exception("Ошибка получения данных для аутентификации: статус " + keyResponse.statusCode());
        }
        String uuid = objectMapper.readTree(keyResponse.body()).get("uuid").asText();
        String data = objectMapper.readTree(keyResponse.body()).get("data").asText();
        String signedData = signDataWithCertificate(data); // Реализовать подпись УКЭП

        HttpResponse<String> tokenResponse = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("https://ismp.crpt.ru/api/v3/auth/cert/"))
                        .header("Content-Type", "application/json;charset=UTF-8")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"uuid\":\"" + uuid + "\", \"data\":\"" + signedData + "\"}"
                        ))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        if (tokenResponse.statusCode() != 200) {
            throw new Exception("Ошибка получения токена: статус " + tokenResponse.statusCode());
        }
        this.authToken = objectMapper.readTree(tokenResponse.body()).get("token").asText();
        this.tokenExpirationTime = System.currentTimeMillis() + 36000000; // 10 часов
    }

    // Placeholder для подписи (требуется реализация с УКЭП)
    private String signDataWithCertificate(String data) throws Exception {
        // Реализация с использованием BouncyCastle или другой библиотеки УКЭП
        throw new UnsupportedOperationException("Подпись УКЭП не реализована");
    }

    private static class DocumentRequestBody {
        public String document_format;
        public String type;
        public String document;
        public String signature;

        public DocumentRequestBody(String document_format, String type, String document, String signature) {
            this.document_format = document_format;
            this.type = type;
            this.document = document;
            this.signature = signature;
        }
    }

    public static class IntroductionDocument {
        public Description description = new Description();
        public String doc_id;
        public String doc_status;
        public String doc_type;
        public boolean importRequest;
        public String owner_inn;
        public String participant_inn;
        public String producer_inn;
        public String production_date;
        public String production_type;
        public List<Product> products = new ArrayList<>();
        public String reg_date;
        public String reg_number;

        public static class Description {
            public String participantInn;
        }

        public static class Product {
            public String certificate_document; // CONFORMITY_CERTIFICATE или CONFORMITY_DECLARATION
            public String certificate_document_date;
            public String certificate_document_number;
            public String owner_inn;
            public String producer_inn;
            public String production_date;
            public String tnved_code; // 10-значный код ТН ВЭД
            public String uit_code; // Обязателен, если нет uitu_code
            public String uitu_code; // Обязателен, если нет uit_code
        }

        public void validate() {
            if (participant_inn == null || participant_inn.isEmpty()) {
                throw new IllegalArgumentException("participant_inn обязателен");
            }
            if (products.isEmpty()) {
                throw new IllegalArgumentException("products обязателен и не может быть пустым");
            }
            if (production_date != null && !production_date.isEmpty()) {
                try {
                    LocalDate.parse(production_date); // Проверка формата даты
                } catch (Exception e) {
                    throw new IllegalArgumentException("Неверный формат production_date: " + production_date);
                }
            }
            if (!List.of("OWN_PRODUCTION", "CONTRACT_PRODUCTION").contains(production_type)) {
                throw new IllegalArgumentException("Недопустимое значение production_type");
            }
            for (Product product : products) {
                if ((product.uit_code == null || product.uit_code.isEmpty()) && (product.uitu_code == null || product.uitu_code.isEmpty())) {
                    throw new IllegalArgumentException("Должен быть указан хотя бы один из кодов: uit_code или uitu_code");
                }
            }
        }
    }

    public enum ApiErrorCode {
        FIELD_NOT_FILLED("01", "Не заполнено поле"),
        INVALID_FORMAT("03", "Недопустимый формат значения"),
        VALUE_NOT_FOUND("06", "Значение не найдено в БД"),
        // Добавить остальные коды из документации (стр. 150–155)

        private final String code;
        private final String description;

        ApiErrorCode(String code, String description) {
            this.code = code;
            this.description = description;
        }

        public static ApiErrorCode fromCode(String code) {
            return Arrays.stream(values()).filter(e -> e.code.equals(code)).findFirst().orElse(null);
        }
        }
}