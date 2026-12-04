package org.MagnaSync;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Objects;
import oshi.hardware.NetworkIF;
import oshi.spi.SystemInfoFactory;
import oshi.spi.SystemInfoProvider;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Main {

    private static final String SLACK_WEBHOOK_URL = System.getenv("SLACK_WEBHOOK_URL");
    private static final String MAC_ADDRESS = System.getenv().getOrDefault("MAC_ADDRESS", "50:ed:3c:0e:25:ef");
    private static final HttpClient SLACK_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    public static void main(String[] args) throws InterruptedException {

        DBConnectionProvider dbConnectionProvider = new DBConnectionProvider();
        JdbcTemplate connection = dbConnectionProvider.getConnection();

//        O Script vai capturar velocidade de download, upload e latência

        SystemInfoProvider si = SystemInfoFactory.create();
        List<NetworkIF> placas = si.getHardware().getNetworkIFs();
        System.out.println(placas);

//        A máquina precisa estar cadastrada (pelo programa Python) para o Java saber o equipamento
        int equipamentoId = esperarEquipamento(connection, placas);
        System.out.println("Equipamento encontrado: id " + equipamentoId);

        cadastrarParametrosRede(connection, equipamentoId);

//        Cada medida de rede é um componente; os parâmetros são cadastrados se necessário
        int componenteDownload = buscarComponente(connection, "rede - download");
        int componenteUpload = buscarComponente(connection, "rede - upload");
        int componenteLatencia = buscarComponente(connection, "rede - latencia");
        int componenteDownloadPercent = buscarComponente(connection, "rede - download (%)");
        int componenteUploadPercent = buscarComponente(connection, "rede - upload (%)");

//        Largura de banda (capacidade do link em Mb/s) detectada localmente, sem alterar o banco
        Integer larguraBanda = larguraBandaMbps(placas);
        System.out.println("Largura de banda: " + (larguraBanda == null ? "não identificada" : larguraBanda + " Mb/s"));

        int parametroDownload = buscarParametro(connection, equipamentoId, componenteDownload);
        int parametroUpload = buscarParametro(connection, equipamentoId, componenteUpload);
        int parametroLatencia = buscarParametro(connection, equipamentoId, componenteLatencia);

        int parametroDownloadPercent = buscarParametro(connection, equipamentoId, componenteDownloadPercent);
        int parametroUploadPercent = buscarParametro(connection, equipamentoId, componenteUploadPercent);

        int categoriaAtencao = buscarCategoria(connection, "atencão");
        int categoriaCritico = buscarCategoria(connection, "critico");
        TransactionTemplate transacao = new TransactionTemplate(
                new DataSourceTransactionManager(Objects.requireNonNull(connection.getDataSource())));
        int estadoAnteriorLatencia = 0;
        int estadoAnteriorDownload = 0;
        int estadoAnteriorUpload = 0;

        long recebidoAntes = totalRecebido(placas);
        long enviadoAntes = totalEnviado(placas);

        while (true) {
            Thread.sleep(5000);

            long recebidoAgora = totalRecebido(placas);
            long enviadoAgora = totalEnviado(placas);

            double downloadMbps = ((recebidoAgora - recebidoAntes) * 8.0) / 1_000_000.0 / 60.0;
            double uploadMbps = ((enviadoAgora - enviadoAntes) * 8.0) / 1_000_000.0 / 60.0;

            boolean bandaValida = larguraBanda != null && larguraBanda > 0;
            double downloadPercent = bandaValida ? (downloadMbps / larguraBanda) * 100 : 0;
            double uploadPercent = bandaValida ? (uploadMbps / larguraBanda) * 100 : 0;

            double latenciaMs = obterLatencia("8.8.8.8");


            System.out.printf("Download: %.1f Mb/s | Upload: %.1f Mb/s | Latência: %.1f ms%n", downloadMbps, uploadMbps, latenciaMs);
            if (larguraBanda != null && larguraBanda > 0) {
                System.out.printf("Uso do link: download %.1f%% | upload %.1f%% (de %d Mb/s)%n",
                        downloadPercent, uploadPercent, larguraBanda);
            }

//          inserindo no banco
            inserirLeitura(connection, equipamentoId, componenteDownload, parametroDownload, downloadMbps);
            inserirLeitura(connection, equipamentoId, componenteUpload, parametroUpload, uploadMbps);
            if (latenciaMs >= 0 && Double.isFinite(latenciaMs)) {
                int estado = classificarLatencia(latenciaMs);
                estadoAnteriorLatencia = monitorarAlerta(connection, transacao,
                        equipamentoId, componenteLatencia, parametroLatencia, latenciaMs,
                        estado, estadoAnteriorLatencia, categoriaAtencao, categoriaCritico,
                        String.format(Locale.US, "⚠️ PACS %d | Rede - Latência em %.1f ms (limite %s)",
                                equipamentoId, latenciaMs, classificarEstado(estado)));
            } else {
                System.out.println("Latência indisponível: falha na medição.");
            }
            if (bandaValida) {
                int estadoDownload = classificarUtilizacao(downloadPercent);
                int estadoUpload = classificarUtilizacao(uploadPercent);
                estadoAnteriorDownload = monitorarAlerta(connection, transacao,
                        equipamentoId, componenteDownloadPercent, parametroDownloadPercent, downloadPercent,
                        estadoDownload, estadoAnteriorDownload, categoriaAtencao, categoriaCritico,
                        String.format(Locale.US, "⚠️ PACS %d | Rede - Download em %.1f%% (%.1f Mb/s) (limite %s)",
                                equipamentoId, downloadPercent, downloadMbps, classificarEstado(estadoDownload)));
                estadoAnteriorUpload = monitorarAlerta(connection, transacao,
                        equipamentoId, componenteUploadPercent, parametroUploadPercent, uploadPercent,
                        estadoUpload, estadoAnteriorUpload, categoriaAtencao, categoriaCritico,
                        String.format(Locale.US, "⚠️ PACS %d | Rede - Upload em %.1f%% (%.1f Mb/s) (limite %s)",
                                equipamentoId, uploadPercent, uploadMbps, classificarEstado(estadoUpload)));
            }

            recebidoAntes = recebidoAgora;
            enviadoAntes = enviadoAgora;

        }
    }

    private static int classificarLatencia(double valor) {
        return valor > 90 ? 2 : valor > 30 ? 1 : 0;
    }

    private static int classificarUtilizacao(double valor) {
        return valor >= 90 ? 2 : valor >= 80 ? 1 : 0;
    }

    private static String classificarEstado(int estado) {
        return switch (estado) {
            case 1 -> "atencao";
            case 2 -> "critico";
            default -> "normal";
        };
    }

    private static int monitorarAlerta(JdbcTemplate connection, TransactionTemplate transacao,
                                       int equipamentoId, int componenteId, int parametroId, double valor,
                                       int estadoAtual, int estadoAnterior, int categoriaAtencao, int categoriaCritico,
                                       String mensagem) {
        boolean novoAlerta = estadoAtual > estadoAnterior;
        transacao.executeWithoutResult(status -> {
            int leituraId = inserirLeitura(connection, equipamentoId, componenteId, parametroId, valor);
            if (novoAlerta) {
                inserirAlerta(connection, leituraId, estadoAtual == 2 ? categoriaCritico : categoriaAtencao);
            }
        });
        // Enviar somente depois de confirmar a transação no MySQL.
        if (novoAlerta) {
            enviarSlack(mensagem);
        }
        return estadoAtual;
    }

    private static void enviarSlack(String mensagem) {
        if (SLACK_WEBHOOK_URL == null || SLACK_WEBHOOK_URL.isBlank()) {
            System.out.println("SLACK_WEBHOOK_URL não configurado.");
            return;
        }
        try {
            StringBuilder json = new StringBuilder("{\"text\":\"");
            for (int i = 0; i < mensagem.length(); i++) {
                char c = mensagem.charAt(i);
                if (c == '"' || c == '\\') {
                    json.append('\\').append(c);
                } else if (c < 32) {
                    json.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                } else {
                    json.append(c);
                }
            }
            json.append("\"}");
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(SLACK_WEBHOOK_URL))
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .timeout(Duration.ofSeconds(5))
                    .POST(HttpRequest.BodyPublishers.ofString(json.toString()))
                    .build();
            HttpResponse<String> response = SLACK_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200 && "ok".equals(response.body().trim())) {
                System.out.println("Alerta enviado ao Slack!");
            } else {
                System.out.println("Falha no Slack: HTTP " + response.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | IllegalArgumentException e) {
            System.out.println("Falha ao enviar alerta ao Slack.");
        }
    }

    private static int esperarEquipamento(JdbcTemplate connection, List<NetworkIF> placas) throws InterruptedException {
        while (true) {
            for (NetworkIF placa : placas) {
                String mac = placa.getMacaddr();
                if (mac == null || mac.isBlank()) {
                    continue;
                }
                List<Integer> ids = connection.queryForList(
                        "SELECT id FROM equipamento WHERE mac_adress = ? LIMIT 1",
                        Integer.class, mac.toUpperCase());
                if (!ids.isEmpty()) {
                    return ids.get(0);
                }
            }
            System.out.println("Máquina ainda não cadastrada no banco. Cadastre pelo programa Python. Nova tentativa em 15s...");
            Thread.sleep(15000);
        }
    }

    private static int buscarComponente(JdbcTemplate connection, String tipo) {
        List<Integer> ids = connection.queryForList(
                "SELECT c.id FROM componente c JOIN tipoComponente t ON t.id = c.fkTipo WHERE t.tipo = ? LIMIT 1",
                Integer.class, tipo);
        if (ids.isEmpty()) {
            throw new IllegalStateException("Componente '" + tipo + "' não existe no banco. Rode o arquivo rede.sql.");
        }
        return ids.get(0);
    }

    private static void cadastrarParametrosRede(JdbcTemplate connection, int equipamentoId) {
        int quantidade = connection.update("""
                INSERT INTO parametro (id, fkEquipamento, fkComponente, metrica)
                SELECT 1, ?, c.id, NULL
                FROM componente c
                JOIN tipoComponente tc ON tc.id = c.fkTipo
                WHERE tc.tipo IN (
                    'rede - download',
                    'rede - upload',
                    'rede - latencia',
                    'rede - download (%)',
                    'rede - upload (%)'
                )
                AND NOT EXISTS (
                    SELECT 1 FROM parametro p
                    WHERE p.fkEquipamento = ?
                    AND p.fkComponente = c.id
                )
                """, equipamentoId, equipamentoId);
        System.out.println("Parâmetros de rede cadastrados: " + quantidade
                + " | Equipamento: " + equipamentoId);
    }

    private static int buscarParametro(JdbcTemplate connection, int equipamentoId, int componenteId) {
        List<Integer> ids = connection.queryForList(
                "SELECT id FROM parametro WHERE fkEquipamento = ? AND fkComponente = ?",
                Integer.class, equipamentoId, componenteId);
        if (ids.size() != 1) {
            throw new IllegalStateException("Esperado exatamente um parâmetro cadastrado para equipamento "
                    + equipamentoId + " e componente " + componenteId + "; encontrados: " + ids.size());
        }
        return ids.get(0);
    }

    private static int buscarCategoria(JdbcTemplate connection, String classificacao) {
        return Objects.requireNonNull(connection.queryForObject(
                "SELECT id FROM categoria_alerta WHERE classificacao = ?", Integer.class, classificacao));
    }

    private static Integer larguraBandaMbps(List<NetworkIF> placas) {

        NetworkIF melhor = null;

        for (NetworkIF placa : placas) {

            placa.updateAttributes();

            if (placa.getSpeed() >= 1_000_000
                    && (melhor == null
                    || placa.getBytesRecv() > melhor.getBytesRecv())) {

                melhor = placa;
            }
        }

        // Captura original para máquinas físicas
        if (melhor != null) {
            return (int) (melhor.getSpeed() / 1_000_000);
        }

        // Alternativa para a interface da nossa EC2 t3.small
        for (NetworkIF placa : placas) {

            if (placa.getName().equals("ens5")) {

                System.out.println(
                        "EC2: utilizando banda base de 128 Mb/s"
                );

                return 128;
            }
        }

        return null;
    }

    private static int inserirLeitura(JdbcTemplate connection, int equipamentoId, int componenteId, int parametroId, double valor) {
        KeyHolder chave = new GeneratedKeyHolder();
        connection.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO leitura (fkEquipamento, fkComponente, fkMetrica, valor, data_hora) VALUES (?, ?, ?, ?, NOW())",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setInt(1, equipamentoId);
            ps.setInt(2, componenteId);
            ps.setInt(3, parametroId);
            ps.setDouble(4, valor);
            return ps;
        }, chave);
        return Objects.requireNonNull(chave.getKey()).intValue();
    }

    private static void inserirAlerta(JdbcTemplate connection, int leituraId, int categoriaAlertaId) {
        connection.update(
                "INSERT INTO alerta (data_hora, leitura_id, categoria_alerta_id) "
                        + "SELECT data_hora, id, ? FROM leitura WHERE id = ?",
                categoriaAlertaId, leituraId);
    }

    private static double obterLatencia(String host) {
        long inicio = System.currentTimeMillis();
        try (Socket socket = new Socket()) {
            int porta = (host.equals("8.8.8.8") || host.equals("1.1.1.1")) ? 53 : 80;
            socket.connect(new InetSocketAddress(host, porta), 1000);
            return (double) (System.currentTimeMillis() - inicio);
        } catch (IOException e) {
            return obterLatenciaPing(host);
        }
    }

    private static double obterLatenciaPing(String host) {
        try {
            boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
            ProcessBuilder pb = isWindows
                    ? new ProcessBuilder("ping", "-n", "1", "-w", "1000", host)
                    : new ProcessBuilder("ping", "-c", "1", "-W", "1", host);

            Process processo = pb.start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(processo.getInputStream()))) {
                String linha;
                Pattern pattern = Pattern.compile("(?:tempo|time)[=<]([0-9]+(?:\\.[0-9]+)?)\\s*ms", Pattern.CASE_INSENSITIVE);
                while ((linha = reader.readLine()) != null) {
                    Matcher matcher = pattern.matcher(linha);
                    if (matcher.find()) {
                        return Double.parseDouble(matcher.group(1));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return -1.0;
    }

    private static long totalRecebido(List<NetworkIF> placas) {
        long total = 0;
        for (NetworkIF placa : placas) {
            placa.updateAttributes();
            total += placa.getBytesRecv();
        }
        return total;
    }

    private static long totalEnviado(List<NetworkIF> placas) {
        long total = 0;
        for (NetworkIF placa : placas) {
            placa.updateAttributes();
            total += placa.getBytesSent();
        }
        return total;
    }

}
