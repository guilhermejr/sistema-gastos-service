package net.guilhermejr.sistema.gastosservice.service;

import net.guilhermejr.sistema.gastosservice.api.response.ConexaoBancoItemResponse;
import net.guilhermejr.sistema.gastosservice.api.response.ConexaoBancoResponse;
import net.guilhermejr.sistema.gastosservice.client.PluggyClient;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

public class ConexaoBancoServiceTest {

    private static final Instant AGORA = Instant.parse("2026-10-11T13:00:00Z");

    private static PluggyClient.Item item(String status, String ultima, String desligada, String consentimento) {
        return item("i1", status, ultima, desligada, consentimento);
    }

    private static PluggyClient.Item item(String id, String status, String ultima, String desligada, String consentimento) {
        return new PluggyClient.Item(id, status, "SUCCESS", OffsetDateTime.parse(ultima),
                OffsetDateTime.parse(ultima).plusDays(1), desligada == null ? null : OffsetDateTime.parse(desligada),
                OffsetDateTime.parse(consentimento));
    }

    @Test
    @DisplayName("Atualizada ontem, sem erro e com o consentimento longe: nada a avisar")
    public void tudo_certo() {

        Assertions.assertEquals(List.of(), ConexaoBancoService.alertas(
                item("UPDATED", "2026-10-10T15:02:02Z", null, "2027-10-10T14:36:40Z"), AGORA));

    }

    @Test
    @DisplayName("Avisa erro de login, atualização desligada, dados de mais de 26h e consentimento a menos de 30 dias")
    public void avisos() {

        List<String> alertas = ConexaoBancoService.alertas(
                item("LOGIN_ERROR", "2026-10-09T15:02:02Z", "2026-10-10T00:00:00Z", "2026-10-30T14:36:40Z"), AGORA);

        Assertions.assertEquals(4, alertas.size());
        Assertions.assertTrue(alertas.get(0).contains("LOGIN_ERROR"));
        Assertions.assertTrue(alertas.get(2).contains("09/10/2026 às 12:02"), alertas.get(2));
        Assertions.assertTrue(alertas.get(3).contains("30/10/2026"));

    }

    @Test
    @DisplayName("Uma conexão só: os horários dela e os alertas sem o nome do banco")
    public void uma_conexao() {

        ConexaoBancoResponse conexao = ConexaoBancoService.juntar(
                List.of(item("UPDATED", "2026-10-09T15:02:02Z", null, "2027-10-10T14:36:40Z")), Map.of(), AGORA);

        Assertions.assertEquals("UPDATED", conexao.getStatus());
        Assertions.assertEquals(LocalDateTime.parse("2026-10-09T15:02:02"), conexao.getAtualizado());
        Assertions.assertEquals(1, conexao.getAlertas().size());
        Assertions.assertTrue(conexao.getAlertas().getFirst().startsWith("Os dados do banco"), conexao.getAlertas().getFirst());
        Assertions.assertEquals(1, conexao.getConexoes().size());
        Assertions.assertNull(conexao.getConexoes().getFirst().getBanco());

    }

    @Test
    @DisplayName("Duas conexões: a atualização mais antiga, o consentimento que vence antes, a situação com erro e o banco nos alertas")
    public void duas_conexoes() {

        ConexaoBancoResponse conexao = ConexaoBancoService.juntar(List.of(
                item("i1", "UPDATED", "2026-10-11T10:00:00Z", null, "2027-10-10T14:36:40Z"),
                item("i2", "LOGIN_ERROR", "2026-10-11T08:00:00Z", null, "2027-05-01T00:00:00Z")),
                Map.of("i1", "Itaú", "i2", "Nubank"), AGORA);

        Assertions.assertEquals("LOGIN_ERROR", conexao.getStatus());
        Assertions.assertEquals(LocalDateTime.parse("2026-10-11T08:00:00"), conexao.getAtualizado());
        Assertions.assertEquals(LocalDateTime.parse("2026-10-12T08:00:00"), conexao.getProximaAtualizacao());
        Assertions.assertEquals(LocalDateTime.parse("2027-05-01T00:00:00"), conexao.getConsentimentoExpira());
        Assertions.assertEquals(List.of("Nubank: A conexão com o banco precisa de atenção no Meu Pluggy (situação LOGIN_ERROR)."),
                conexao.getAlertas());
        Assertions.assertEquals(List.of("Itaú", "Nubank"), conexao.getConexoes().stream().map(ConexaoBancoItemResponse::getBanco).toList());
        Assertions.assertEquals(LocalDateTime.parse("2026-10-11T10:00:00"), conexao.getConexoes().get(0).getAtualizado());
        Assertions.assertEquals(LocalDateTime.parse("2026-10-12T08:00:00"), conexao.getConexoes().get(1).getProximaAtualizacao());

    }

}
