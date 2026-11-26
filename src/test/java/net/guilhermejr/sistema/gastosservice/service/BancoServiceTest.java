package net.guilhermejr.sistema.gastosservice.service;

import net.guilhermejr.sistema.gastosservice.api.mapper.CartaoMapper;
import net.guilhermejr.sistema.gastosservice.api.mapper.TransacaoBancoMapper;
import net.guilhermejr.sistema.gastosservice.api.response.SincronizacaoBancoResponse;
import net.guilhermejr.sistema.gastosservice.client.PluggyClient;
import net.guilhermejr.sistema.gastosservice.domain.entity.Cartao;
import net.guilhermejr.sistema.gastosservice.domain.repository.CartaoRepository;
import net.guilhermejr.sistema.gastosservice.domain.repository.TransacaoBancoRepository;
import net.guilhermejr.sistema.gastosservice.domain.entity.TransacaoBanco;
import net.guilhermejr.sistema.gastosservice.domain.enums.TipoLancamento;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;

public class BancoServiceTest {

    private static final LocalDate FATURA = LocalDate.of(2026, 11, 6);

    private static PluggyClient.Transacao transacao(String valor, String data, String status, PluggyClient.DadosCartao dados) {
        return new PluggyClient.Transacao("t1", " AMAZON BRSAO PAULO05/11 ", new BigDecimal(valor), OffsetDateTime.parse(data),
                status, "Shopping", dados);
    }

    private static PluggyClient.DadosCartao parcela(int numero, int total) {
        return new PluggyClient.DadosCartao(numero, total, OffsetDateTime.parse("2026-06-21T18:00:01Z"), "2026-11", null, "5943");
    }

    @Test
    @DisplayName("O mês da fatura vem do previsto pelo banco")
    public void mes_da_fatura_pelo_previsto() {

        PluggyClient.Transacao t = transacao("10", "2026-10-01T12:00:00Z", "PENDING",
                new PluggyClient.DadosCartao(null, null, null, "2026-11", "f1", null));

        Assertions.assertEquals(YearMonth.of(2026, 11), BancoService.mesDaFatura(t, Map.of("f1", YearMonth.of(2026, 10))));

    }

    @Test
    @DisplayName("Sem o previsto, o mês da fatura vem do vencimento da fatura a que pertence")
    public void mes_da_fatura_pela_fatura() {

        PluggyClient.Transacao t = transacao("-9233.15", "2025-11-05T12:00:00Z", "POSTED",
                new PluggyClient.DadosCartao(null, null, null, null, "f1", null));

        Assertions.assertEquals(YearMonth.of(2025, 11), BancoService.mesDaFatura(t, Map.of("f1", YearMonth.of(2025, 11))));
        Assertions.assertNull(BancoService.mesDaFatura(t, Map.of()));

    }

    @Test
    @DisplayName("Data e hora no fuso local: compra às 19h37 de 09/10 chega como 01h37Z de 10/10 (3h adiantada)")
    public void data_no_fuso_local() {

        TransacaoBanco guardada = new TransacaoBanco();
        BancoService.preencher(guardada, transacao("68.40", "2026-10-10T01:37:18.000Z", "PENDING", null), FATURA);

        Assertions.assertEquals(LocalDate.of(2026, 10, 9), guardada.getData());
        Assertions.assertEquals(LocalTime.of(19, 37), guardada.getHora());

    }

    @Test
    @DisplayName("Compra entre 21h e meia-noite fica no dia em que foi feita")
    public void compra_da_noite_no_dia_certo() {

        TransacaoBanco guardada = new TransacaoBanco();
        BancoService.preencher(guardada, transacao("69.90", "2026-09-29T03:11:03Z", "PENDING", null), FATURA);

        Assertions.assertEquals(LocalDate.of(2026, 9, 28), guardada.getData());
        Assertions.assertEquals(LocalTime.of(21, 11), guardada.getHora());

    }

    @Test
    @DisplayName("Parcela chega à meia-noite (03h UTC): fica sem hora")
    public void parcela_sem_hora() {

        TransacaoBanco guardada = new TransacaoBanco();
        BancoService.preencher(guardada, transacao("999.90", "2026-10-27T03:00:00Z", "PENDING", parcela(5, 11)), FATURA);

        Assertions.assertEquals(LocalDate.of(2026, 10, 27), guardada.getData());
        Assertions.assertNull(guardada.getHora());

    }

    @Test
    @DisplayName("Compra é despesa e valor negativo é estorno, sempre com valor positivo")
    public void tipo_pelo_sinal() {

        TransacaoBanco compra = new TransacaoBanco();
        BancoService.preencher(compra, transacao("82.77", "2026-10-08T16:28:13Z", "PENDING", null), FATURA);
        TransacaoBanco estorno = new TransacaoBanco();
        BancoService.preencher(estorno, transacao("-30.67", "2026-10-08T16:28:13Z", "POSTED", null), FATURA);

        Assertions.assertEquals(TipoLancamento.D, compra.getTipo());
        Assertions.assertEquals(new BigDecimal("82.77"), compra.getValor());
        Assertions.assertTrue(compra.getPendente());
        Assertions.assertEquals(TipoLancamento.R, estorno.getTipo());
        Assertions.assertEquals(new BigDecimal("30.67"), estorno.getValor());
        Assertions.assertFalse(estorno.getPendente());

    }

    @Test
    @DisplayName("Parcela guarda número, total, data da compra e descrição sem espaços nas pontas")
    public void parcela_com_dados_da_compra() {

        TransacaoBanco guardada = new TransacaoBanco();
        BancoService.preencher(guardada, transacao("999.90", "2026-10-27T03:00:00Z", "PENDING", parcela(5, 11)), FATURA);

        Assertions.assertEquals(5, guardada.getParcela());
        Assertions.assertEquals(11, guardada.getTotalParcelas());
        Assertions.assertEquals(LocalDate.of(2026, 6, 21), guardada.getDataCompra());
        Assertions.assertEquals("AMAZON BRSAO PAULO05/11", guardada.getDescricao());
        Assertions.assertEquals("5943", guardada.getFinalCartao());
        Assertions.assertEquals(FATURA, guardada.getFatura());

    }

    @Test
    @DisplayName("Compra à vista não tem parcela, mesmo que o banco mande 1 de 1")
    public void a_vista_sem_parcela() {

        TransacaoBanco guardada = new TransacaoBanco();
        BancoService.preencher(guardada, transacao("50", "2026-10-01T12:00:00Z", "POSTED", parcela(1, 1)), FATURA);

        Assertions.assertNull(guardada.getParcela());
        Assertions.assertNull(guardada.getTotalParcelas());

    }

    @Test
    @DisplayName("Diz se algo mudou: a mesma transação de novo não muda; a pendente que fechou, sim")
    public void detecta_mudanca() {

        TransacaoBanco guardada = new TransacaoBanco();
        Assertions.assertTrue(BancoService.preencher(guardada, transacao("82.77", "2026-10-08T16:28:13Z", "PENDING", null), FATURA));
        Assertions.assertFalse(BancoService.preencher(guardada, transacao("82.77", "2026-10-08T16:28:13Z", "PENDING", null), FATURA));
        Assertions.assertTrue(BancoService.preencher(guardada, transacao("82.77", "2026-10-08T16:28:13Z", "POSTED", null), FATURA));

    }

    @Test
    @DisplayName("A busca no banco guarda no cartão quando foi feita e o limite")
    public void sincronizar_guarda_a_hora_e_o_limite() {

        PluggyClient pluggyClient = Mockito.mock(PluggyClient.class);
        CartaoRepository cartaoRepository = Mockito.mock(CartaoRepository.class);
        BancoService bancoService = new BancoService(pluggyClient, cartaoRepository, Mockito.mock(TransacaoBancoRepository.class),
                null, null, Mockito.mock(CartaoMapper.class), Mockito.mock(TransacaoBancoMapper.class), null, null);
        Mockito.when(pluggyClient.faturas(Mockito.any(), Mockito.any())).thenReturn(List.of());
        Mockito.when(pluggyClient.transacoes(Mockito.any(), Mockito.any())).thenReturn(List.of());
        Mockito.when(pluggyClient.contas(Mockito.any())).thenReturn(List.of(
                new PluggyClient.Conta("outro", null, "CREDIT", null, "OUTRO", "1111", null, new PluggyClient.DadosCredito(new BigDecimal("1000"), new BigDecimal("10"), "2026-11-20"), null),
                new PluggyClient.Conta("c1", null, "CREDIT", null, "PERSONNALITE", "5943", null, new PluggyClient.DadosCredito(new BigDecimal("15500"), new BigDecimal("879.42"), "2026-11-06"), null)));
        Cartao cartao = new Cartao();
        cartao.setDiaVencimento(6);
        cartao.setBancoContaId("c1");
        cartao.setBancoInicioFatura(FATURA);

        SincronizacaoBancoResponse resposta = bancoService.sincronizar(cartao);

        Assertions.assertNotNull(resposta.getSincronizado());
        Assertions.assertEquals(resposta.getSincronizado(), cartao.getBancoSincronizado());
        Assertions.assertEquals(new BigDecimal("15500"), cartao.getBancoLimite());
        Assertions.assertEquals(new BigDecimal("879.42"), cartao.getBancoLimiteDisponivel());
        Assertions.assertEquals(new BigDecimal("879.42"), resposta.getLimiteDisponivel());
        Assertions.assertNull(resposta.getNovoDiaVencimento());
        Mockito.verify(cartaoRepository).save(cartao);

    }

    /** Sincroniza o cartão que vence dia 6 com o banco informando {@code vencimento}. */
    private static SincronizacaoBancoResponse sincronizarComVencimento(CartaoService cartaoService, String vencimento) {
        return sincronizarComVencimento(cartaoService, vencimento, 6, null);
    }

    private static SincronizacaoBancoResponse sincronizarComVencimento(CartaoService cartaoService, String vencimento,
                                                                       int diaVencimento, LocalDate jaVisto) {

        PluggyClient pluggyClient = Mockito.mock(PluggyClient.class);
        FaturaService faturaService = Mockito.mock(FaturaService.class);
        BancoService bancoService = new BancoService(pluggyClient, Mockito.mock(CartaoRepository.class),
                Mockito.mock(TransacaoBancoRepository.class), cartaoService, faturaService, Mockito.mock(CartaoMapper.class),
                Mockito.mock(TransacaoBancoMapper.class), null, null);
        Mockito.when(pluggyClient.faturas(Mockito.any(), Mockito.any())).thenReturn(List.of());
        Mockito.when(pluggyClient.transacoes(Mockito.any(), Mockito.any())).thenReturn(List.of());
        Mockito.when(pluggyClient.contas(Mockito.any())).thenReturn(List.of(new PluggyClient.Conta("c1", null, "CREDIT", null, "PERSONNALITE", "5943",
                null, new PluggyClient.DadosCredito(new BigDecimal("14000"), new BigDecimal("1283.20"), vencimento), null)));
        Mockito.when(faturaService.mesDaFaturaAtual(Mockito.any())).thenReturn(YearMonth.of(2027, 1));
        Cartao cartao = new Cartao();
        cartao.setDiaVencimento(diaVencimento);
        cartao.setDiasFechamento(7);
        cartao.setBancoContaId("c1");
        cartao.setBancoInicioFatura(FATURA);
        cartao.setBancoVencimento(jaVisto);
        SincronizacaoBancoResponse resposta = bancoService.sincronizar(cartao);
        Assertions.assertEquals(vencimento == null ? jaVisto : LocalDate.parse(vencimento.substring(0, 10)), cartao.getBancoVencimento());
        return resposta;

    }

    @Test
    @DisplayName("Vencimento do banco em outro dia muda o vencimento do cartão a partir da fatura em aberto")
    public void banco_mudou_o_vencimento() {

        CartaoService cartaoService = Mockito.mock(CartaoService.class);

        SincronizacaoBancoResponse resposta = sincronizarComVencimento(cartaoService, "2026-12-21");

        Assertions.assertEquals(21, resposta.getNovoDiaVencimento());
        Mockito.verify(cartaoService).mudarVencimento(Mockito.any(), Mockito.eq(21), Mockito.eq(YearMonth.of(2027, 1)));

    }

    @Test
    @DisplayName("Vencimento adiado para o dia útil, ou não informado, não muda o cartão")
    public void adiamento_para_dia_util_nao_muda() {

        CartaoService cartaoService = Mockito.mock(CartaoService.class);

        Assertions.assertNull(sincronizarComVencimento(cartaoService, "2026-09-08").getNovoDiaVencimento());
        Assertions.assertNull(sincronizarComVencimento(cartaoService, "2026-11-06T00:00:00.000Z").getNovoDiaVencimento());
        Assertions.assertNull(sincronizarComVencimento(cartaoService, null).getNovoDiaVencimento());
        Mockito.verifyNoInteractions(cartaoService);

    }

    @Test
    @DisplayName("Ciclo mudado à mão: a fatura do ciclo antigo, que o banco ainda informa, não volta o vencimento")
    public void fatura_ja_vista_nao_muda() {

        CartaoService cartaoService = Mockito.mock(CartaoService.class);

        // Personnalité mudado para o dia 27 em 26/11; o banco segue informando 06/11 até 20/12.
        Assertions.assertNull(sincronizarComVencimento(cartaoService, "2026-11-06", 27, LocalDate.of(2026, 11, 6)).getNovoDiaVencimento());
        // Fecha a primeira no novo dia: 27/12 é domingo, vem 28/12.
        Assertions.assertNull(sincronizarComVencimento(cartaoService, "2026-12-28", 27, LocalDate.of(2026, 11, 6)).getNovoDiaVencimento());
        Mockito.verifyNoInteractions(cartaoService);
        // Uma fatura de outro mês em outro dia volta a mudar.
        Assertions.assertEquals(15, sincronizarComVencimento(cartaoService, "2027-01-15", 27, LocalDate.of(2026, 12, 28)).getNovoDiaVencimento());

    }

}
