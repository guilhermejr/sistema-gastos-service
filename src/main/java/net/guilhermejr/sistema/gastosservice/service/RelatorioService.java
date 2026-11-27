package net.guilhermejr.sistema.gastosservice.service;

import lombok.RequiredArgsConstructor;
import net.guilhermejr.seguranca.jwt.AuthenticationCurrentUserService;
import net.guilhermejr.sistema.gastosservice.api.mapper.LancamentoMapper;
import net.guilhermejr.sistema.gastosservice.api.mapper.MovimentacaoMapper;
import net.guilhermejr.sistema.gastosservice.api.response.CategoriasMensalResponse;
import net.guilhermejr.sistema.gastosservice.api.response.FaturasMensaisResponse;
import net.guilhermejr.sistema.gastosservice.api.response.FaturaResumidaResponse;
import net.guilhermejr.sistema.gastosservice.api.response.RelatorioMensalResponse;
import net.guilhermejr.sistema.gastosservice.api.response.TotaisResponse;
import net.guilhermejr.sistema.gastosservice.api.response.ValorCategoriaResponse;
import net.guilhermejr.sistema.gastosservice.domain.entity.Cartao;
import net.guilhermejr.sistema.gastosservice.domain.entity.Categoria;
import net.guilhermejr.sistema.gastosservice.domain.entity.Conta;
import net.guilhermejr.sistema.gastosservice.domain.entity.Lancamento;
import net.guilhermejr.sistema.gastosservice.domain.enums.TipoLancamento;
import net.guilhermejr.sistema.gastosservice.domain.enums.TipoMovimentacao;
import net.guilhermejr.sistema.gastosservice.domain.repository.LancamentoRepository;
import net.guilhermejr.sistema.gastosservice.domain.repository.MovimentacaoRepository;
import net.guilhermejr.sistema.gastosservice.util.Ciclo;
import net.guilhermejr.sistema.gastosservice.util.ConverteStringUtil;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Entradas e saídas de um ciclo mensal ({@link Ciclo}: o mês do calendário, ou do dia
 * de início que o usuário configurou até a véspera dele no mês seguinte), como o
 * dinheiro passa pelas contas:
 * <ul>
 *   <li>lançamentos em conta, pela data de cada um;</li>
 *   <li>compras de cartão não aparecem uma a uma: cada cartão entra com o total da
 *   fatura que vence no ciclo, na data de vencimento. O que já foi pago dela conta como
 *   realizado e o resto como pendente. Estornos no cartão já vêm descontados do total.</li>
 * </ul>
 * Transferências, depósitos, saques e o pagamento da fatura (a movimentação) não
 * entram nos totais — não são receita nem despesa, e o pagamento contaria a fatura duas
 * vezes. As transferências do ciclo vêm à parte em {@code transferencias}, só para consulta.
 */
@RequiredArgsConstructor
@Service
public class RelatorioService {

    private final LancamentoRepository lancamentoRepository;
    private final RecorrenciaService recorrenciaService;
    private final FaturaService faturaService;
    private final ConfiguracaoService configuracaoService;
    private final LancamentoMapper lancamentoMapper;
    private final MovimentacaoRepository movimentacaoRepository;
    private final MovimentacaoMapper movimentacaoMapper;
    private final ConverteStringUtil converteStringUtil;
    private final AuthenticationCurrentUserService authenticationCurrentUserService;
    private final Clock clock;

    /** O gráfico de faturas mostra os meses já vencidos antes do atual e, do atual em diante, os seguintes. */
    static final int FATURAS_MESES_ANTES = 2;
    static final int FATURAS_MESES_DEPOIS = 10;

    /**
     * Entradas e saídas de um mês pela regra acima, com as listas que as compõem
     * ({@code noCartao}: as compras e estornos das faturas em {@code faturas}).
     */
    public record Calculo(TotaisResponse entradas, TotaisResponse saidas,
                          List<Lancamento> emConta, List<Lancamento> noCartao, List<FaturaResumidaResponse> faturas) {
    }

    @Transactional
    public RelatorioMensalResponse mensal(Integer ano, Integer mes) {

        UUID usuario = authenticationCurrentUserService.getCurrentUser().getId();
        Ciclo ciclo = configuracaoService.ciclo(usuario, converteStringUtil.toYearMonth(ano, mes));

        recorrenciaService.gerarAte(usuario, ateOndeGerar(ciclo));
        Calculo calculo = calcular(usuario, ciclo);
        TotaisResponse entradas = calculo.entradas();
        TotaisResponse saidas = calculo.saidas();

        return RelatorioMensalResponse.builder()
                .ano(ciclo.nome().getYear())
                .mes(ciclo.nome().getMonthValue())
                .inicio(ciclo.inicio())
                .fim(ciclo.fim())
                .entradas(entradas)
                .saidas(saidas)
                .saldoRealizado(entradas.getRealizado().subtract(saidas.getRealizado()))
                .saldoPrevisto(entradas.getTotal().subtract(saidas.getTotal()))
                .lancamentos(lancamentoMapper.mapList(calculo.emConta()))
                .faturas(calculo.faturas())
                .transferencias(movimentacaoMapper.mapList(movimentacaoRepository
                        .findAllByUsuarioAndTipoAndDataBetweenOrderByDataAscIdAsc(usuario, TipoMovimentacao.TRANSFERENCIA, ciclo.inicio(), ciclo.fim())))
                .build();

    }

    /**
     * Despesas e receitas do ciclo por categoria, para os gráficos. Segue a mesma regra
     * do relatório, mas abre as faturas: as despesas são as em conta mais as compras das
     * faturas que vencem no ciclo, cada uma na sua categoria, e as receitas são as em
     * conta. Conta realizado e pendente. Estornos no cartão vêm à parte em
     * {@code estornosCartao}.
     */
    @Transactional
    public CategoriasMensalResponse categorias(Integer ano, Integer mes) {

        UUID usuario = authenticationCurrentUserService.getCurrentUser().getId();
        Ciclo ciclo = configuracaoService.ciclo(usuario, converteStringUtil.toYearMonth(ano, mes));

        recorrenciaService.gerarAte(usuario, ateOndeGerar(ciclo));
        Calculo calculo = calcular(usuario, ciclo);
        List<Lancamento> despesas = Stream.concat(calculo.emConta().stream(), calculo.noCartao().stream()).toList();

        return CategoriasMensalResponse.builder()
                .ano(ciclo.nome().getYear())
                .mes(ciclo.nome().getMonthValue())
                .inicio(ciclo.inicio())
                .fim(ciclo.fim())
                .despesas(porCategoria(despesas, TipoLancamento.D))
                .receitas(porCategoria(calculo.emConta(), TipoLancamento.R))
                .estornosCartao(calculo.noCartao().stream()
                        .filter(l -> l.getTipo() == TipoLancamento.R)
                        .map(Lancamento::getValor)
                        .reduce(BigDecimal.ZERO, BigDecimal::add))
                .build();

    }

    /**
     * Total líquido das faturas de cada cartão por mês de vencimento, para o gráfico:
     * os {@link #FATURAS_MESES_ANTES} meses anteriores ao atual e os
     * {@link #FATURAS_MESES_DEPOIS} a partir dele. É o mês do calendário, não o ciclo:
     * cada barra é a fatura que vence naquele mês. Gera antes as fixas até o fim do
     * último mês, como a tela da fatura faz quando se navega até lá.
     */
    @Transactional
    public FaturasMensaisResponse faturasMensais() {

        UUID usuario = authenticationCurrentUserService.getCurrentUser().getId();
        YearMonth atual = YearMonth.now(clock);
        List<YearMonth> meses = Stream.iterate(atual.minusMonths(FATURAS_MESES_ANTES), m -> m.plusMonths(1))
                .limit(FATURAS_MESES_ANTES + FATURAS_MESES_DEPOIS)
                .toList();
        YearMonth ultimo = meses.getLast();

        recorrenciaService.gerarAte(usuario, ultimo.atEndOfMonth());
        return faturasMensais(meses, lancamentoRepository
                .findAllByUsuarioAndCartaoIsNotNullAndFaturaBetween(usuario, meses.getFirst().atDay(1), ultimo.atEndOfMonth()));

    }

    /**
     * Agrupa as compras por cartão e mês da fatura. Só entram cartões com algum valor no
     * período, na ordem da tela de cadastros.
     */
    static FaturasMensaisResponse faturasMensais(List<YearMonth> meses, List<Lancamento> noCartao) {

        Map<Cartao, Map<YearMonth, List<Lancamento>>> porCartao = noCartao.stream()
                .collect(Collectors.groupingBy(Lancamento::getCartao,
                        Collectors.groupingBy(l -> YearMonth.from(l.getFatura()))));

        List<FaturasMensaisResponse.FaturasCartao> cartoes = porCartao.entrySet().stream()
                .sorted(Comparator.comparing((Map.Entry<Cartao, ?> e) -> e.getKey().getOrdem(), Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(e -> e.getKey().getNome()))
                .map(e -> new FaturasMensaisResponse.FaturasCartao(e.getKey().getId(), e.getKey().getNome(), meses.stream()
                        .map(m -> FaturaService.liquido(e.getValue().getOrDefault(m, List.of())))
                        .toList()))
                .filter(c -> c.getValores().stream().anyMatch(v -> v.signum() != 0))
                .toList();

        return FaturasMensaisResponse.builder()
                .meses(meses.stream().map(m -> new FaturasMensaisResponse.Mes(m.getYear(), m.getMonthValue())).toList())
                .cartoes(cartoes)
                .build();

    }

    /** Soma os lançamentos do tipo por categoria, da maior para a menor (empate pelo nome). */
    public static List<ValorCategoriaResponse> porCategoria(List<Lancamento> lancamentos, TipoLancamento tipo) {

        Map<Categoria, BigDecimal> somas = lancamentos.stream()
                .filter(l -> l.getTipo() == tipo)
                .collect(Collectors.groupingBy(Lancamento::getCategoria, LinkedHashMap::new,
                        Collectors.reducing(BigDecimal.ZERO, Lancamento::getValor, BigDecimal::add)));
        return somas.entrySet().stream()
                .map(e -> new ValorCategoriaResponse(e.getKey().getId(), e.getKey().getDescricao(), e.getValue()))
                .sorted(Comparator.comparing(ValorCategoriaResponse::getValor).reversed()
                        .thenComparing(ValorCategoriaResponse::getDescricao))
                .toList();

    }

    /**
     * Até onde gerar as ocorrências fixas antes de {@link #calcular}: o fim do ciclo e o
     * das faturas que vencem nele (a do mês seguinte ao início junta compras até o fim
     * daquele mês).
     */
    public static LocalDate ateOndeGerar(Ciclo ciclo) {
        return ciclo.mesInicio().plusMonths(1).atEndOfMonth();
    }

    /**
     * Calcula o ciclo com todas as contas. Quem chama gera antes as ocorrências fixas
     * até {@link #ateOndeGerar}.
     */
    public Calculo calcular(UUID usuario, Ciclo ciclo) {
        return calcular(usuario, ciclo, conta -> true);
    }

    /**
     * Calcula o ciclo só com as contas que {@code entra} aceita: os lançamentos nelas e as
     * faturas dos cartões que elas pagam (cartão sem conta de pagamento entra sempre). Os
     * cards de Receitas e Despesas do dashboard usam a mesma regra do relatório, mas só
     * com as contas que entram no Saldo. Quem chama gera antes as ocorrências fixas até
     * {@link #ateOndeGerar}.
     *
     * <p>Entra cada fatura (cartão e mês, buscada pelo mês inteiro como em todo o resto)
     * que <b>venceu de fato</b> dentro do ciclo: o vencimento é o gravado nos lançamentos
     * dela, não o dia atual do cartão. Quando o dia muda, as faturas já pagas guardam o
     * antigo — a do Personnalité de 06/11/2026, paga antes da mudança para o dia 27, pelo
     * dia atual cairia em 27/11, no ciclo seguinte. Com dias diferentes no mesmo mês vale
     * o maior: os pendentes são regravados no dia atual, a informação mais nova. Depois de
     * uma mudança de dia, um ciclo pode ter duas faturas do mesmo cartão, ou nenhuma.
     */
    public Calculo calcular(UUID usuario, Ciclo ciclo, Predicate<Conta> entra) {

        List<Lancamento> emConta = lancamentoRepository
                .findAllByUsuarioAndDataBetweenOrderByDataAscIdAsc(usuario, ciclo.inicio(), ciclo.fim())
                .stream().filter(l -> l.getConta() != null && entra.test(l.getConta())).toList();

        // O ciclo atravessa no máximo dois meses, os mesmos em que pode cair o vencimento.
        YearMonth primeiro = ciclo.mesInicio();
        Map<Cartao, Map<YearMonth, List<Lancamento>>> porFatura = lancamentoRepository
                .findAllByUsuarioAndCartaoIsNotNullAndFaturaBetween(usuario, primeiro.atDay(1), primeiro.plusMonths(1).atEndOfMonth())
                .stream()
                .filter(l -> l.getCartao().getConta() == null || entra.test(l.getCartao().getConta()))
                .collect(Collectors.groupingBy(Lancamento::getCartao, Collectors.groupingBy(l -> YearMonth.from(l.getFatura()))));

        List<FaturaResumidaResponse> faturas = new ArrayList<>();
        List<Lancamento> noCartao = new ArrayList<>();
        porFatura.forEach((cartao, porMes) -> porMes.forEach((mes, lancamentos) -> {
            LocalDate vencimento = lancamentos.stream().map(Lancamento::getFatura).max(Comparator.naturalOrder()).orElseThrow();
            if (ciclo.contem(vencimento)) {
                faturas.add(faturaService.resumo(cartao, mes, lancamentos, vencimento));
                noCartao.addAll(lancamentos);
            }
        }));
        faturas.sort(Comparator.comparing(FaturaResumidaResponse::getVencimento).thenComparing(FaturaResumidaResponse::getCartaoNome));

        TotaisResponse entradas = totais(emConta, TipoLancamento.R);
        TotaisResponse saidasEmConta = totais(emConta, TipoLancamento.D);
        BigDecimal faturasPendente = faturas.stream().map(FaturaResumidaResponse::getPendente).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal faturasTotal = faturas.stream().map(FaturaResumidaResponse::getTotal).reduce(BigDecimal.ZERO, BigDecimal::add);
        TotaisResponse saidas = TotaisResponse.de(
                saidasEmConta.getRealizado().add(faturasTotal.subtract(faturasPendente)),
                saidasEmConta.getPendente().add(faturasPendente));

        return new Calculo(entradas, saidas, emConta, noCartao, faturas);

    }

    private TotaisResponse totais(List<Lancamento> lancamentos, TipoLancamento tipo) {

        BigDecimal realizado = BigDecimal.ZERO;
        BigDecimal pendente = BigDecimal.ZERO;
        for (Lancamento l : lancamentos) {
            if (l.getTipo() != tipo) {
                continue;
            }
            if (l.getRealizado()) {
                realizado = realizado.add(l.getValor());
            } else {
                pendente = pendente.add(l.getValor());
            }
        }
        return TotaisResponse.de(realizado, pendente);

    }

}
