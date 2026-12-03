package org.MagnaSync;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public class SlackService {

    private static final String WEBHOOK_URL = System.getenv("WEBHOOK_URL");

    private static final HttpClient client =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();

    public static void enviarSlack(String mensagem) {

        if (WEBHOOK_URL == null || WEBHOOK_URL.isBlank()) {
            System.out.println("Webhook do Slack não configurado.");
            return;
        }

        try {

            String json = """
                    {"text": "%s"}
                    """.formatted(mensagem
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\n", "\\n")
                    .replace("\r", "\\r")
                    .replace("\t", "\\t"));

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(WEBHOOK_URL))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(5))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();

            HttpResponse<String> response = client.send(
                    request,
                    HttpResponse.BodyHandlers.ofString()
            );

            if (response.statusCode() == 200) {
                System.out.println("Alerta enviado ao Slack!");
            } else {
                System.out.println(
                        "Erro Slack: " + response.statusCode()
                );
            }

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            System.out.println("Falha ao enviar alerta ao Slack.");
        }
    }
}
