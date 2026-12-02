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
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Main {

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
        int componenteDownload = buscarComponente(connection, "Rede - Download");
        int componenteUpload = buscarComponente(connection, "Rede - Upload");
        int componenteLatencia = buscarComponente(connection, "Rede - Latência");
        int componenteDownloadPercent = buscarComponente(connection, "Rede - Download (%)");
        int componenteUploadPercent = buscarComponente(connection, "Rede - Upload (%)");

//        Largura de banda (capacidade do link em Mb/s) detectada localmente, sem alterar o banco
        Integer larguraBanda = larguraBandaMbps(placas);
        System.out.println("Largura de banda: " + (larguraBanda == null ? "não identificada" : larguraBanda + " Mb/s"));

        int parametroDownload = buscarParametro(connection, equipamentoId, componenteDownload);
        int parametroUpload = buscarParametro(connection, equipamentoId, componenteUpload);
        int parametroLatencia = buscarParametro(connection, equipamentoId, componenteLatencia);

        int parametroDownloadPercent = buscarParametro(connection, equipamentoId, componenteDownloadPercent);
        int parametroUploadPercent = buscarParametro(connection, equipamentoId, componenteUploadPercent);

        int categoriaAtencao = buscarCategoria(connection, "Atenção");
        int categoriaCritico = buscarCategoria(connection, "Crítico");
        TransactionTemplate transacao = new TransactionTemplate(
                new DataSourceTransactionManager(Objects.requireNonNull(connection.getDataSource())));
        int estadoAnterior = 0;

        long recebidoAntes = totalRecebido(placas);
        long enviadoAntes = totalEnviado(placas);

        while (true) {
            Thread.sleep(60000);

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
                int estadoAtual = latenciaMs > 90 ? 2 : latenciaMs > 30 ? 1 : 0;
                // Registra apenas entrada em Atenção ou escalada para Crítico.
                int categoria = estadoAtual > estadoAnterior
                        ? (estadoAtual == 2 ? categoriaCritico : categoriaAtencao) : 0;
                transacao.executeWithoutResult(status -> {
                    int leituraId = inserirLeitura(connection, equipamentoId,
                            componenteLatencia, parametroLatencia, latenciaMs);
                    if (categoria != 0) {
                        inserirAlerta(connection, leituraId, categoria);
                    }
                });
                estadoAnterior = estadoAtual;
            } else {
                System.out.println("Latência indisponível: falha na medição.");
            }
            if (bandaValida) {
                inserirLeitura(connection, equipamentoId, componenteDownloadPercent, parametroDownloadPercent, downloadPercent);
                inserirLeitura(connection, equipamentoId, componenteUploadPercent, parametroUploadPercent, uploadPercent);
            }

            recebidoAntes = recebidoAgora;
            enviadoAntes = enviadoAgora;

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
                    'Rede - Download',
                    'Rede - Upload',
                    'Rede - Latência',
                    'Rede - Download (%)',
                    'Rede - Upload (%)'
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
            if (placa.getSpeed() > 0
                    && (melhor == null || placa.getBytesRecv() > melhor.getBytesRecv())) {
                melhor = placa;
            }
        }
//        getSpeed() vem em bits/s -> converte para Mb/s
        return melhor == null ? null : (int) (melhor.getSpeed() / 1_000_000);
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
