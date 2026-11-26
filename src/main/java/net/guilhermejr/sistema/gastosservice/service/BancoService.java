package net.guilhermejr.sistema.gastosservice.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import net.guilhermejr.seguranca.jwt.AuthenticationCurrentUserService;
import net.guilhermejr.sistema.gastosservice.api.mapper.CartaoMapper;
import net.guilhermejr.sistema.gastosservice.api.mapper.TransacaoBancoMapper;
import net.guilhermejr.sistema.gastosservice.api.request.CartaoBancoRequest;
import net.guilhermejr.sistema.gastosservice.api.response.CartaoBancoResponse;
import net.guilhermejr.sistema.gastosservice.api.response.CartaoResponse;
import net.guilhermejr.sistema.gastosservice.api.response.SincronizacaoBancoResponse;
import net.guilhermejr.sistema.gastosservice.api.response.TransacaoBancoResponse;
import net.guilhermejr.sistema.gastosservice.client.PluggyClient;
import net.guilhermejr.sistema.gastosservice.domain.entity.Cartao;
import net.guilhermejr.sistema.gastosservice.domain.entity.TransacaoBanco;
import net.guilhermejr.sistema.gastosservice.domain.enums.SituacaoTransacaoBanco;
import net.guilhermejr.sistema.gastosservice.domain.enums.TipoLancamento;
import net.guilhermejr.sistema.gastosservice.domain.repository.CartaoRepository;
import net.guilhermejr.sistema.gastosservice.domain.repository.TransacaoBancoRepository;
import net.guilhermejr.sistema.gastosservice.exception.ExceptionDefault;
import net.guilhermejr.sistema.gastosservice.util.CalendarioUtil;
import net.guilhermejr.sistema.gastosservice.util.ConverteStringUtil;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Transações do cartão buscadas no banco (pelo Meu Pluggy), guardadas para conciliar
 * com os lançamentos. Buscar não cria nem altera lançamento nenhum.
 *
 * <p>Só quem tem credenciais da Pluggy vê e liga cartões ao banco, e cada um só os da
 * própria conexão; para os demais a integração não existe.
 */
@Log4j2
@RequiredArgsConstructor
@Service
public class BancoService {

    /** O banco informa datas em UTC; a compra das 22h de um dia não pode virar o dia seguinte. */
    private static final ZoneId FUSO = ZoneId.of("America/Bahia");

    private final PluggyClient pluggyClient;
    private final CartaoRepository cartaoRepository;
    private final TransacaoBancoRepository transacaoBancoRepository;
    private final CartaoService cartaoService;
    private final FaturaService faturaService;
    private final CartaoMapper cartaoMapper;
    private final TransacaoBancoMapper transacaoBancoMapper;
    private final ConverteStringUtil converteStringUtil;
    private final AuthenticationCurrentUserService authenticationCurrentUserService;

    /** Cartões de crédito da conexão com o banco. Vazio para quem não tem a integração. */
    public List<CartaoBancoResponse> cartoesDoBanco() {

        if (!pluggyClient.liberadoPara(usuario())) {
            return List.of();
        }
        return pluggyClient.contas(pluggyClient.autenticar(usuario())).stream()
                .filter(conta -> "CREDIT".equals(conta.type()))
                .map(conta -> new CartaoBancoResponse(conta.id(), conta.name(),
                        cartaoRepository.findByBancoContaId(conta.id()).map(Cartao::getId).orElse(null)))
                .toList();

    }

    /**
     * Liga o cartão a um cartão do banco, ou desliga com o id vazio. A busca começa na
     * fatura atual do cartão: o que já passou foi lançado sem o banco e não é conciliado.
     */
    @Transactional
    public CartaoResponse ligar(Long cartaoId, CartaoBancoRequest cartaoBancoRequest) {

        verificarLiberado();
        Cartao cartao = cartaoService.cartaoDoUsuario(cartaoId);
        String bancoContaId = Optional.ofNullable(cartaoBancoRequest.getBancoContaId()).map(String::trim)
                .filter(id -> !id.isEmpty()).orElse(null);

        if (Objects.equals(bancoContaId, cartao.getBancoContaId())) {
            return cartaoMapper.mapObject(cartao);
        }

        // Trocar ou desligar descarta o que veio do cartão anterior e ainda não foi revisado.
        List<TransacaoBanco> anteriores = transacaoBancoRepository.findAllByCartao(cartao);
        if (anteriores.stream().anyMatch(t -> t.getSituacao() != SituacaoTransacaoBanco.A_REVISAR)) {
            throw new ExceptionDefault("O cartão já tem transações do banco conciliadas. Não é possível trocar a ligação.");
        }

        if (bancoContaId == null) {
            transacaoBancoRepository.deleteAll(anteriores);
            cartao.setBancoContaId(null);
            cartao.setBancoInicioFatura(null);
            limparBanco(cartao);
            log.info("Cartão {} desligado do banco", cartaoId);
            return cartaoMapper.mapObject(cartaoRepository.save(cartao));
        }

        boolean existe = pluggyClient.contas(pluggyClient.autenticar(usuario())).stream()
                .anyMatch(conta -> "CREDIT".equals(conta.type()) && conta.id().equals(bancoContaId));
        if (!existe) {
            throw new ExceptionDefault("Cartão do banco não encontrado.");
        }
        cartaoRepository.findByBancoContaId(bancoContaId).ifPresent(outro -> {
            throw new ExceptionDefault("Esse cartão do banco já está ligado ao cartão " + outro.getNome() + ".");
        });

        transacaoBancoRepository.deleteAll(anteriores);
        cartao.setBancoContaId(bancoContaId);
        limparBanco(cartao);
        cartao.setBancoInicioFatura(CalendarioUtil.vencimentoNoMes(faturaService.mesDaFaturaAtual(cartao), cartao.getDiaVencimento()));
        log.info("Cartão {} ligado ao banco a partir da fatura de {}", cartaoId, cartao.getBancoInicioFatura());
        return cartaoMapper.mapObject(cartaoRepository.save(cartao));

    }

    @Transactional
    public SincronizacaoBancoResponse sincronizar(Long cartaoId) {

        verificarLiberado();
        return sincronizar(cartaoService.cartaoDoUsuario(cartaoId));

    }

    /**
     * Busca todas as transações do cartão no banco e guarda as das faturas a partir de
     * {@code bancoInicioFatura}. A transação já guardada é atualizada (uma pendente pode
     * mudar de valor ou fechar); a pendente que o banco deixou de informar, e que ninguém
     * revisou, é apagada. Situação e revisão nunca são tocadas aqui.
     */
    @Transactional
    public SincronizacaoBancoResponse sincronizar(Cartao cartao) {

        if (cartao.getBancoContaId() == null) {
            throw new ExceptionDefault("O cartão não está ligado ao banco.");
        }

        PluggyClient.Sessao sessao = pluggyClient.autenticar(cartao.getUsuario());
        Optional<PluggyClient.DadosCredito> credito = pluggyClient.contas(sessao).stream()
                .filter(conta -> conta.id().equals(cartao.getBancoContaId()) && conta.creditData() != null)
                .findFirst()
                .map(PluggyClient.Conta::creditData);
        // Antes das transações: elas são guardadas no dia de vencimento do cartão. Só uma
        // fatura fechada de outro mês conta: a que já foi vista (ou a do ciclo antigo, depois
        // de o ciclo ser mudado à mão) continua sendo informada até a próxima fechar.
        Optional<LocalDate> vencimentoBanco = credito.map(PluggyClient.DadosCredito::vencimento);
        Integer novoDiaVencimento = vencimentoBanco
                .filter(vencimento -> cartao.getBancoVencimento() == null
                        || !YearMonth.from(vencimento).equals(YearMonth.from(cartao.getBancoVencimento())))
                .filter(vencimento -> !CalendarioUtil.mesmoVencimento(vencimento, cartao.getDiaVencimento()))
                .map(LocalDate::getDayOfMonth)
                .orElse(null);
        vencimentoBanco.ifPresent(cartao::setBancoVencimento);
        if (novoDiaVencimento != null) {
            int anterior = cartao.getDiaVencimento();
            cartao.setDiaVencimento(novoDiaVencimento);
            cartaoService.mudarVencimento(cartao, novoDiaVencimento, faturaService.mesDaFaturaAtual(cartao));
            log.info("Cartão {}: o banco informou vencimento em {}; dia {} → {}", cartao.getId(),
                    credito.get().vencimento(), anterior, novoDiaVencimento);
        }

        Map<String, YearMonth> mesPorFatura = pluggyClient.faturas(sessao, cartao.getBancoContaId()).stream()
                .collect(Collectors.toMap(PluggyClient.Fatura::id, fatura -> YearMonth.from(local(fatura.dueDate())), (a, b) -> a));
        List<PluggyClient.Transacao> doBanco = pluggyClient.transacoes(sessao, cartao.getBancoContaId());

        YearMonth inicio = YearMonth.from(cartao.getBancoInicioFatura());
        Map<String, TransacaoBanco> guardadas = transacaoBancoRepository.findAllByCartao(cartao).stream()
                .collect(Collectors.toMap(TransacaoBanco::getBancoId, Function.identity()));

        Set<String> vistas = new HashSet<>();
        List<TransacaoBanco> salvar = new ArrayList<>();
        int novas = 0;
        int atualizadas = 0;
        for (PluggyClient.Transacao transacao : doBanco) {
            YearMonth mes = mesDaFatura(transacao, mesPorFatura);
            if (mes == null || mes.isBefore(inicio)) {
                continue;
            }
            vistas.add(transacao.id());
            TransacaoBanco guardada = guardadas.get(transacao.id());
            if (guardada == null) {
                guardada = new TransacaoBanco();
                guardada.setCartao(cartao);
                guardada.setBancoId(transacao.id());
                guardada.setSituacao(SituacaoTransacaoBanco.A_REVISAR);
                guardada.setUsuario(cartao.getUsuario());
                preencher(guardada, transacao, CalendarioUtil.vencimentoNoMes(mes, cartao.getDiaVencimento()));
                salvar.add(guardada);
                novas++;
            } else if (preencher(guardada, transacao, CalendarioUtil.vencimentoNoMes(mes, cartao.getDiaVencimento()))) {
                salvar.add(guardada);
                atualizadas++;
            }
        }
        transacaoBancoRepository.saveAll(salvar);

        List<TransacaoBanco> sumiram = guardadas.values().stream()
                .filter(t -> !vistas.contains(t.getBancoId()) && t.getSituacao() == SituacaoTransacaoBanco.A_REVISAR)
                .toList();
        transacaoBancoRepository.deleteAll(sumiram);
        credito.ifPresent(dados -> {
            cartao.setBancoLimite(dados.creditLimit());
            cartao.setBancoLimiteDisponivel(dados.availableCreditLimit());
        });
        cartao.setBancoSincronizado(LocalDateTime.now(ZoneOffset.UTC));
        cartaoRepository.save(cartao);

        log.info("Cartão {}: {} transações do banco ({} novas, {} atualizadas, {} removidas)",
                cartao.getId(), vistas.size(), novas, atualizadas, sumiram.size());
        return new SincronizacaoBancoResponse(novas, atualizadas, sumiram.size(), vistas.size(), cartao.getBancoSincronizado(),
                cartao.getBancoLimite(), cartao.getBancoLimiteDisponivel(), novoDiaVencimento);

    }

    /** Trocar ou desfazer a ligação apaga o que veio do cartão do banco anterior. */
    private static void limparBanco(Cartao cartao) {
        cartao.setBancoSincronizado(null);
        cartao.setBancoVencimento(null);
        cartao.setBancoLimite(null);
        cartao.setBancoLimiteDisponivel(null);
    }

    /** As transações do banco na fatura do mês, da mais recente para a mais antiga. */
    public List<TransacaoBancoResponse> fatura(Long cartaoId, Integer ano, Integer mes) {

        verificarLiberado();
        Cartao cartao = cartaoService.cartaoDoUsuario(cartaoId);
        YearMonth mesFatura = converteStringUtil.toYearMonth(ano, mes);
        return transacaoBancoMapper.mapList(transacaoBancoRepository.findAllByCartaoAndFaturaBetweenOrderByDataDescIdDesc(
                cartao, mesFatura.atDay(1), mesFatura.atEndOfMonth()));

    }

    /**
     * O mês da fatura em que o banco pôs a transação: o previsto ({@code billForecastDate})
     * ou, sem ele, o vencimento da fatura a que ela pertence. Sem nenhum dos dois, null.
     */
    static YearMonth mesDaFatura(PluggyClient.Transacao transacao, Map<String, YearMonth> mesPorFatura) {

        PluggyClient.DadosCartao dados = transacao.creditCardMetadata();
        if (dados == null) {
            return null;
        }
        if (dados.billForecastDate() != null && !dados.billForecastDate().isBlank()) {
            return YearMonth.parse(dados.billForecastDate());
        }
        return dados.billId() == null ? null : mesPorFatura.get(dados.billId());

    }

    /** Copia os dados do banco para a transação guardada e diz se algo mudou. */
    static boolean preencher(TransacaoBanco guardada, PluggyClient.Transacao transacao, LocalDate fatura) {

        PluggyClient.DadosCartao dados = Optional.ofNullable(transacao.creditCardMetadata())
                .orElse(new PluggyClient.DadosCartao(null, null, null, null, null, null));
        boolean parcelada = dados.totalInstallments() != null && dados.totalInstallments() > 1;
        String descricao = Optional.ofNullable(transacao.description()).map(String::trim).orElse("");

        TipoLancamento tipo = transacao.amount().signum() < 0 ? TipoLancamento.R : TipoLancamento.D;
        Object[] antes = valores(guardada);
        guardada.setTipo(tipo);
        guardada.setDescricao(descricao.length() > 255 ? descricao.substring(0, 255) : descricao);
        guardada.setValor(transacao.amount().abs().setScale(2, RoundingMode.HALF_UP));
        guardada.setData(localCartao(transacao.date()).toLocalDate());
        guardada.setHora(hora(transacao.date()));
        guardada.setDataCompra(dados.purchaseDate() == null ? null : localCartao(dados.purchaseDate()).toLocalDate());
        guardada.setFatura(fatura);
        guardada.setParcela(parcelada ? dados.installmentNumber() : null);
        guardada.setTotalParcelas(parcelada ? dados.totalInstallments() : null);
        guardada.setPendente("PENDING".equals(transacao.status()));
        guardada.setFinalCartao(dados.cardNumber());
        guardada.setCategoriaBanco(transacao.category());
        return !Arrays.equals(antes, valores(guardada));

    }

    private static Object[] valores(TransacaoBanco t) {
        return new Object[]{t.getTipo(), t.getDescricao(), t.getValor(), t.getData(), t.getHora(), t.getDataCompra(), t.getFatura(),
                t.getParcela(), t.getTotalParcelas(), t.getPendente(), t.getFinalCartao(), t.getCategoriaBanco()};
    }

    static LocalDate local(OffsetDateTime dataHora) {
        return dataHora.atZoneSameInstant(FUSO).toLocalDate();
    }

    /**
     * Data e hora de uma transação do cartão no fuso local. A hora da compra chega 3h
     * adiantada: a feita às 19h42 em Salvador vem como 01h42Z, não 22h42Z. Meia-noite em
     * ponto (03h00Z) é o banco sem hora — a data da parcela —, e essa não tem o desvio.
     */
    static LocalDateTime localCartao(OffsetDateTime dataHora) {
        LocalDateTime local = dataHora.atZoneSameInstant(FUSO).toLocalDateTime();
        return semHora(local) ? local : local.minusHours(3);
    }

    /** Vazia quando o banco não informa a hora (meia-noite em ponto). */
    static LocalTime hora(OffsetDateTime dataHora) {
        LocalDateTime local = dataHora.atZoneSameInstant(FUSO).toLocalDateTime();
        return semHora(local) ? null : localCartao(dataHora).toLocalTime().truncatedTo(ChronoUnit.MINUTES);
    }

    private static boolean semHora(LocalDateTime local) {
        return local.toLocalTime().equals(LocalTime.MIDNIGHT);
    }

    private void verificarLiberado() {

        if (!pluggyClient.liberadoPara(usuario())) {
            throw new ExceptionDefault("A integração com o banco não está disponível.");
        }

    }

    private UUID usuario() {
        return authenticationCurrentUserService.getCurrentUser().getId();
    }

}
