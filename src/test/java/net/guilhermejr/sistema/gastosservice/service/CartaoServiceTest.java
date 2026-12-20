package net.guilhermejr.sistema.gastosservice.service;

import net.guilhermejr.seguranca.jwt.AuthenticationCurrentUserService;
import net.guilhermejr.sistema.gastosservice.api.mapper.CartaoMapper;
import net.guilhermejr.sistema.gastosservice.api.request.CartaoRequest;
import net.guilhermejr.sistema.gastosservice.domain.entity.Conta;
import net.guilhermejr.sistema.gastosservice.domain.entity.Cartao;
import net.guilhermejr.sistema.gastosservice.domain.entity.Lancamento;
import net.guilhermejr.sistema.gastosservice.domain.repository.CartaoRepository;
import net.guilhermejr.sistema.gastosservice.domain.repository.LancamentoRepository;
import net.guilhermejr.sistema.gastosservice.domain.repository.MovimentacaoRepository;
import net.guilhermejr.sistema.gastosservice.domain.repository.RecorrenciaRepository;
import net.guilhermejr.sistema.gastosservice.exception.ExceptionDefault;
import net.guilhermejr.sistema.gastosservice.util.CalendarioUtil;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.YearMonth;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public class CartaoServiceTest {

    /** Vence dia 10 e fecha dia 3: a compra de 07/10 cai na fatura de novembro. */
    private static final LocalDate COMPRA = LocalDate.of(2026, 10, 7);
    private static final YearMonth NATURAL = YearMonth.of(2026, 11);

    private CartaoService cartaoService;
    private MovimentacaoRepository movimentacaoRepository;
    private Lancamento lancamento;

    @BeforeEach
    public void preparar() {

        movimentacaoRepository = Mockito.mock(MovimentacaoRepository.class);
        cartaoService = new CartaoService(Mockito.mock(CartaoRepository.class), Mockito.mock(LancamentoRepository.class),
                movimentacaoRepository, Mockito.mock(RecorrenciaRepository.class), Mockito.mock(ContaService.class), Mockito.mock(CartaoMapper.class),
                Mockito.mock(AuthenticationCurrentUserService.class), Clock.systemDefaultZone());

        Cartao cartao = new Cartao();
        cartao.setDiaVencimento(10);
        cartao.setDiasFechamento(7);
        lancamento = new Lancamento();
        lancamento.setCartao(cartao);
        lancamento.setData(COMPRA);
        cartaoService.posicionarNaFatura(lancamento, false);

    }

    @Test
    @DisplayName("Transfere para a próxima fatura e marca como transferida")
    public void transfere_para_a_proxima() {

        cartaoService.transferirParaFatura(lancamento, NATURAL.plusMonths(1));

        Assertions.assertEquals(LocalDate.of(2026, 12, 10), lancamento.getFatura());
        Assertions.assertTrue(lancamento.getFaturaTransferida());

    }

    @Test
    @DisplayName("Aceita a fatura imediatamente anterior à natural")
    public void aceita_a_fatura_anterior() {

        cartaoService.transferirParaFatura(lancamento, NATURAL.minusMonths(1));

        Assertions.assertEquals(LocalDate.of(2026, 10, 10), lancamento.getFatura());
        Assertions.assertTrue(lancamento.getFaturaTransferida());

    }

    @Test
    @DisplayName("Recusa duas faturas antes da natural")
    public void recusa_duas_faturas_antes() {

        Assertions.assertThrows(ExceptionDefault.class, () -> cartaoService.transferirParaFatura(lancamento, NATURAL.minusMonths(2)));
        Assertions.assertEquals(LocalDate.of(2026, 11, 10), lancamento.getFatura());

    }

    @Test
    @DisplayName("Voltar para a natural tira a marca de transferida")
    public void voltar_para_a_natural_desmarca() {

        cartaoService.transferirParaFatura(lancamento, NATURAL.minusMonths(1));
        cartaoService.transferirParaFatura(lancamento, NATURAL);

        Assertions.assertEquals(LocalDate.of(2026, 11, 10), lancamento.getFatura());
        Assertions.assertFalse(lancamento.getFaturaTransferida());

    }

    @Test
    @DisplayName("Reposicionar mantém a compra na fatura anterior escolhida")
    public void reposicionar_mantem_a_anterior() {

        cartaoService.transferirParaFatura(lancamento, NATURAL.minusMonths(1));
        cartaoService.posicionarNaFatura(lancamento, true);

        Assertions.assertEquals(LocalDate.of(2026, 10, 10), lancamento.getFatura());
        Assertions.assertTrue(lancamento.getFaturaTransferida());

    }

    @Test
    @DisplayName("Reposicionar devolve à natural a escolha que a nova data deixou para trás")
    public void reposicionar_devolve_escolha_que_ficou_para_tras() {

        cartaoService.transferirParaFatura(lancamento, NATURAL.minusMonths(1));
        lancamento.setData(LocalDate.of(2026, 11, 7));
        cartaoService.posicionarNaFatura(lancamento, true);

        Assertions.assertEquals(LocalDate.of(2026, 12, 10), lancamento.getFatura());
        Assertions.assertFalse(lancamento.getFaturaTransferida());

    }

    private void faturaPaga(YearMonth mes) {
        Mockito.when(movimentacaoRepository.existsByCartaoAndFaturaBetween(Mockito.any(), Mockito.eq(mes.atDay(1)), Mockito.eq(mes.atEndOfMonth())))
                .thenReturn(true);
    }

    @Test
    @DisplayName("Recusa levar para a fatura anterior já paga")
    public void recusa_fatura_anterior_paga() {

        faturaPaga(NATURAL.minusMonths(1));

        ExceptionDefault erro = Assertions.assertThrows(ExceptionDefault.class,
                () -> cartaoService.transferirParaFatura(lancamento, NATURAL.minusMonths(1)));
        Assertions.assertTrue(erro.getMessage().contains("já foi paga"));
        Assertions.assertEquals(LocalDate.of(2026, 11, 10), lancamento.getFatura());

    }

    @Test
    @DisplayName("Recusa voltar uma compra transferida para a fatura já paga")
    public void recusa_voltar_para_fatura_paga() {

        cartaoService.transferirParaFatura(lancamento, NATURAL.plusMonths(1));
        faturaPaga(NATURAL);

        Assertions.assertThrows(ExceptionDefault.class, () -> cartaoService.transferirParaFatura(lancamento, NATURAL));
        Assertions.assertEquals(LocalDate.of(2026, 12, 10), lancamento.getFatura());

    }

    @Test
    @DisplayName("Levar para a frente não olha se a fatura foi paga")
    public void levar_para_frente_ignora_pagamento() {

        faturaPaga(NATURAL.plusMonths(1));
        cartaoService.transferirParaFatura(lancamento, NATURAL.plusMonths(1));

        Assertions.assertEquals(LocalDate.of(2026, 12, 10), lancamento.getFatura());

    }

    private static Lancamento pendente(Cartao cartao, LocalDate data) {
        Lancamento l = new Lancamento();
        l.setCartao(cartao);
        l.setData(data);
        l.setRealizado(false);
        l.setFaturaTransferida(false);
        l.setFatura(CalendarioUtil.vencimentoDaCompra(data, cartao.getDiaVencimento(), cartao.getDiasFechamento()));
        return l;
    }

    @Test
    @DisplayName("Vencimento mudado pelo banco: a fatura fechada fica, da aberta em diante segue o novo ciclo")
    public void mudar_vencimento_pelo_banco() {

        LancamentoRepository lancamentoRepository = Mockito.mock(LancamentoRepository.class);
        CartaoService servico = new CartaoService(Mockito.mock(CartaoRepository.class), lancamentoRepository,
                Mockito.mock(MovimentacaoRepository.class), Mockito.mock(RecorrenciaRepository.class), Mockito.mock(ContaService.class),
                Mockito.mock(CartaoMapper.class), Mockito.mock(AuthenticationCurrentUserService.class), Clock.systemDefaultZone());

        // Vencia dia 6 (fechando dia 29/30) e passa a vencer dia 25 (fechando dia 18).
        Cartao cartao = new Cartao();
        cartao.setDiaVencimento(6);
        cartao.setDiasFechamento(7);
        cartao.setBancoInicioFatura(LocalDate.of(2026, 11, 6));
        Lancamento fechada = pendente(cartao, LocalDate.of(2026, 11, 20));   // 06/12, fatura que já fechou
        Lancamento antesDoFechamento = pendente(cartao, LocalDate.of(2026, 12, 5));  // 06/01
        Lancamento noFechamento = pendente(cartao, LocalDate.of(2026, 12, 18));      // 06/01
        Lancamento parcela = pendente(cartao, LocalDate.of(2027, 3, 26));            // 06/04
        Lancamento parcelaDoDia5 = parcela(pendente(cartao, LocalDate.of(2026, 12, 5)));  // 06/01
        Mockito.when(lancamentoRepository.findAllByCartaoAndRealizadoFalse(cartao))
                .thenReturn(List.of(fechada, antesDoFechamento, noFechamento, parcela, parcelaDoDia5));

        // Em 19/12, com o novo ciclo, a fatura aberta é a de janeiro.
        servico.mudarVencimento(cartao, 25, YearMonth.of(2027, 1));

        Assertions.assertEquals(25, cartao.getDiaVencimento());
        Assertions.assertEquals(LocalDate.of(2026, 11, 25), cartao.getBancoInicioFatura());
        Assertions.assertEquals(LocalDate.of(2026, 12, 25), fechada.getFatura());
        // Comprada antes do novo fechamento (18/12): o banco a pôs na fatura de dezembro.
        Assertions.assertEquals(LocalDate.of(2026, 12, 25), antesDoFechamento.getFatura());
        Assertions.assertEquals(LocalDate.of(2027, 1, 25), noFechamento.getFatura());
        Assertions.assertEquals(LocalDate.of(2027, 4, 25), parcela.getFatura());
        // Pela data iria para dezembro, que já tem a parcela anterior: fica em janeiro.
        Assertions.assertEquals(LocalDate.of(2027, 1, 25), parcelaDoDia5.getFatura());
        Assertions.assertTrue(parcelaDoDia5.getFaturaTransferida());

    }

    @Test
    @DisplayName("Parcela fica uma fatura depois da anterior, não pela própria data")
    public void parcela_segue_a_primeira_e_nao_a_data() {

        LancamentoRepository lancamentoRepository = Mockito.mock(LancamentoRepository.class);
        CartaoService servico = new CartaoService(Mockito.mock(CartaoRepository.class), lancamentoRepository,
                Mockito.mock(MovimentacaoRepository.class), Mockito.mock(RecorrenciaRepository.class), Mockito.mock(ContaService.class),
                Mockito.mock(CartaoMapper.class), Mockito.mock(AuthenticationCurrentUserService.class), Clock.systemDefaultZone());

        // O caso real: vence dia 6 e fecha 7 dias antes; a fatura de 06/03/2027 fecha em 27/02.
        Cartao cartao = new Cartao();
        cartao.setDiaVencimento(6);
        cartao.setDiasFechamento(7);
        UUID compra = UUID.randomUUID();
        Lancamento primeira = pendente(cartao, LocalDate.of(2026, 11, 27));   // 06/12/2026
        primeira.setParcelamento(compra);
        primeira.setParcela(1);
        Lancamento quarta = pendente(cartao, LocalDate.of(2027, 2, 27));
        quarta.setParcelamento(compra);
        quarta.setParcela(4);
        Mockito.when(lancamentoRepository.findFirstByParcelamentoOrderByParcelaAsc(compra)).thenReturn(Optional.of(primeira));

        servico.posicionarNaFatura(quarta, true);

        // Pela data iria para abril; três faturas depois da primeira é março.
        Assertions.assertEquals(LocalDate.of(2027, 3, 6), quarta.getFatura());
        Assertions.assertFalse(quarta.getFaturaTransferida());

        // Sem parcela anterior no banco (a primeira foi apagada), vale a data.
        Mockito.when(lancamentoRepository.findFirstByParcelamentoOrderByParcelaAsc(compra)).thenReturn(Optional.of(quarta));
        servico.posicionarNaFatura(quarta, true);
        Assertions.assertEquals(LocalDate.of(2027, 4, 6), quarta.getFatura());

    }

    private static Lancamento parcela(Lancamento lancamento) {
        lancamento.setParcelamento(UUID.randomUUID());
        lancamento.setParcela(3);
        lancamento.setTotalParcelas(10);
        return lancamento;
    }

    /**
     * O caso real do Personnalité: vencia dia 6 (fechando 30/10 a fatura de novembro), passou
     * a vencer dia 27 com fechamento dia 20 e o banco pulou novembro — a fatura de 27/12 fica
     * com tudo de 30/10 a 19/12. A troca é feita à mão em 26/11.
     */
    private CartaoService servicoEm(LocalDate hoje, LancamentoRepository lancamentoRepository, CartaoRepository cartaoRepository) {
        Clock clock = Clock.fixed(hoje.atStartOfDay(ZoneId.of("America/Bahia")).toInstant(), ZoneId.of("America/Bahia"));
        AuthenticationCurrentUserService usuario = Mockito.mock(AuthenticationCurrentUserService.class, Mockito.RETURNS_DEEP_STUBS);
        return new CartaoService(cartaoRepository, lancamentoRepository, Mockito.mock(MovimentacaoRepository.class),
                Mockito.mock(RecorrenciaRepository.class), Mockito.mock(ContaService.class), Mockito.mock(CartaoMapper.class),
                usuario, clock);
    }

    private static Cartao personnalite() {
        Conta conta = new Conta();
        conta.setId(1L);
        Cartao cartao = new Cartao();
        cartao.setId(30L);
        cartao.setNome("Personnalité");
        cartao.setDiaVencimento(6);
        cartao.setDiasFechamento(7);
        cartao.setConta(conta);
        cartao.setBancoContaId("c1");
        cartao.setBancoInicioFatura(LocalDate.of(2026, 11, 6));
        return cartao;
    }

    private static CartaoRequest para27(Boolean mudancaNoBanco) {
        return CartaoRequest.builder().nome("Personnalité").diaVencimento(27).diasFechamento(7).contaId(1L)
                .mudancaNoBanco(mudancaNoBanco).build();
    }

    @Test
    @DisplayName("Ciclo mudado no banco: a fatura aberta absorve tudo até o novo fechamento e as parcelas ficam no mês")
    public void ciclo_mudado_no_banco() {

        LancamentoRepository lancamentoRepository = Mockito.mock(LancamentoRepository.class);
        CartaoRepository cartaoRepository = Mockito.mock(CartaoRepository.class);
        Cartao cartao = personnalite();
        Mockito.when(cartaoRepository.findByIdAndUsuario(Mockito.eq(30L), Mockito.any())).thenReturn(Optional.of(cartao));
        Mockito.when(cartaoRepository.save(Mockito.any())).thenAnswer(i -> i.getArgument(0));

        Lancamento compraDe05Nov = pendente(cartao, LocalDate.of(2026, 11, 5));       // 06/12
        Lancamento compraDe25Nov = pendente(cartao, LocalDate.of(2026, 11, 25));      // 06/12
        Lancamento fixaDe02Dez = pendente(cartao, LocalDate.of(2026, 12, 2));         // 06/01
        Lancamento fixaDe28Dez = pendente(cartao, LocalDate.of(2026, 12, 28));        // 06/01
        Lancamento parcelaDe16Nov = parcela(pendente(cartao, LocalDate.of(2026, 11, 16)));  // 06/12
        Lancamento parcelaDe16Dez = parcela(pendente(cartao, LocalDate.of(2026, 12, 16)));  // 06/01
        Lancamento parcelaDe26Dez = parcela(pendente(cartao, LocalDate.of(2026, 12, 26)));  // 06/01
        Mockito.when(lancamentoRepository.findAllByCartaoAndRealizadoFalse(cartao)).thenReturn(List.of(
                compraDe05Nov, compraDe25Nov, fixaDe02Dez, fixaDe28Dez, parcelaDe16Nov, parcelaDe16Dez, parcelaDe26Dez));

        servicoEm(LocalDate.of(2026, 11, 26), lancamentoRepository, cartaoRepository).atualizar(30L, para27(true));

        Assertions.assertEquals(27, cartao.getDiaVencimento());
        Assertions.assertEquals(LocalDate.of(2026, 11, 27), cartao.getBancoInicioFatura());
        // A fatura de novembro (06/11) é a que o banco ainda informa como fechada.
        Assertions.assertEquals(LocalDate.of(2026, 11, 6), cartao.getBancoVencimento());
        // Pela data, a de 05/11 iria para 27/11, fatura que não existe: fica na aberta.
        Assertions.assertEquals(LocalDate.of(2026, 12, 27), compraDe05Nov.getFatura());
        Assertions.assertTrue(compraDe05Nov.getFaturaTransferida());
        Assertions.assertEquals(LocalDate.of(2026, 12, 27), compraDe25Nov.getFatura());
        Assertions.assertFalse(compraDe25Nov.getFaturaTransferida());
        // Antes do fechamento de 20/12: entra na fatura longa de dezembro.
        Assertions.assertEquals(LocalDate.of(2026, 12, 27), fixaDe02Dez.getFatura());
        Assertions.assertFalse(fixaDe02Dez.getFaturaTransferida());
        Assertions.assertEquals(LocalDate.of(2027, 1, 27), fixaDe28Dez.getFatura());
        // Uma parcela por fatura: a de 16/12 não se junta à de 16/11.
        Assertions.assertEquals(LocalDate.of(2026, 12, 27), parcelaDe16Nov.getFatura());
        Assertions.assertEquals(LocalDate.of(2027, 1, 27), parcelaDe16Dez.getFatura());
        Assertions.assertTrue(parcelaDe16Dez.getFaturaTransferida());
        Assertions.assertEquals(LocalDate.of(2027, 1, 27), parcelaDe26Dez.getFatura());
        Assertions.assertFalse(parcelaDe26Dez.getFaturaTransferida());

        // Editar a parcela depois não a tira do mês escolhido.
        servicoEm(LocalDate.of(2026, 11, 26), lancamentoRepository, cartaoRepository).posicionarNaFatura(parcelaDe16Dez, true);
        Assertions.assertEquals(LocalDate.of(2027, 1, 27), parcelaDe16Dez.getFatura());

    }

    @Test
    @DisplayName("Sem a opção do banco, mudar o ciclo recalcula tudo o que está pendente pela data")
    public void ciclo_mudado_sem_banco() {

        LancamentoRepository lancamentoRepository = Mockito.mock(LancamentoRepository.class);
        CartaoRepository cartaoRepository = Mockito.mock(CartaoRepository.class);
        Cartao cartao = personnalite();
        Mockito.when(cartaoRepository.findByIdAndUsuario(Mockito.eq(30L), Mockito.any())).thenReturn(Optional.of(cartao));
        Mockito.when(cartaoRepository.save(Mockito.any())).thenAnswer(i -> i.getArgument(0));
        Lancamento compraDe05Nov = pendente(cartao, LocalDate.of(2026, 11, 5));
        Lancamento parcelaDe16Dez = parcela(pendente(cartao, LocalDate.of(2026, 12, 16)));
        Mockito.when(lancamentoRepository.findAllByCartaoAndRealizadoFalse(cartao)).thenReturn(List.of(compraDe05Nov, parcelaDe16Dez));

        servicoEm(LocalDate.of(2026, 11, 26), lancamentoRepository, cartaoRepository).atualizar(30L, para27(false));

        Assertions.assertEquals(LocalDate.of(2026, 11, 27), compraDe05Nov.getFatura());
        Assertions.assertEquals(LocalDate.of(2026, 12, 27), parcelaDe16Dez.getFatura());
        Assertions.assertNull(cartao.getBancoVencimento());

    }
}
