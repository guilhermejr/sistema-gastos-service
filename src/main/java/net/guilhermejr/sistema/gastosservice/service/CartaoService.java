package net.guilhermejr.sistema.gastosservice.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import net.guilhermejr.seguranca.jwt.AuthenticationCurrentUserService;
import net.guilhermejr.sistema.gastosservice.api.mapper.CartaoMapper;
import net.guilhermejr.sistema.gastosservice.api.request.CartaoRequest;
import net.guilhermejr.sistema.gastosservice.api.response.CartaoResponse;
import net.guilhermejr.sistema.gastosservice.domain.entity.Cartao;
import net.guilhermejr.sistema.gastosservice.domain.entity.Conta;
import net.guilhermejr.sistema.gastosservice.domain.entity.Lancamento;
import net.guilhermejr.sistema.gastosservice.domain.repository.CartaoRepository;
import net.guilhermejr.sistema.gastosservice.domain.repository.LancamentoRepository;
import net.guilhermejr.sistema.gastosservice.domain.repository.MovimentacaoRepository;
import net.guilhermejr.sistema.gastosservice.domain.repository.RecorrenciaRepository;
import net.guilhermejr.sistema.gastosservice.exception.ExceptionDefault;
import net.guilhermejr.sistema.gastosservice.exception.ExceptionNotFound;
import net.guilhermejr.sistema.gastosservice.util.CalendarioUtil;
import net.guilhermejr.sistema.gastosservice.util.OrdemUtil;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Log4j2
@RequiredArgsConstructor
@Service
public class CartaoService {

    private final CartaoRepository cartaoRepository;
    private final LancamentoRepository lancamentoRepository;
    private final MovimentacaoRepository movimentacaoRepository;
    private final RecorrenciaRepository recorrenciaRepository;
    private final ContaService contaService;
    private final CartaoMapper cartaoMapper;
    private final AuthenticationCurrentUserService authenticationCurrentUserService;
    private final Clock clock;

    public List<CartaoResponse> retornar(boolean somenteAtivos) {

        UUID usuario = usuario();
        List<Cartao> cartoes = somenteAtivos
                ? cartaoRepository.findAllByUsuarioAndAtivoTrueOrderByOrdemAscNomeAsc(usuario)
                : cartaoRepository.findAllByUsuarioOrderByOrdemAscNomeAsc(usuario);
        return cartaoMapper.mapList(cartoes);

    }

    public CartaoResponse retornarUm(Long id) {

        return cartaoMapper.mapObject(cartaoDoUsuario(id));

    }

    @Transactional
    public CartaoResponse inserir(CartaoRequest cartaoRequest) {

        UUID usuario = usuario();
        String nome = cartaoRequest.getNome().trim();
        verificaSeExisteCartao(usuario, nome, null);

        Cartao cartao = new Cartao();
        cartao.setNome(nome);
        cartao.setDiaVencimento(cartaoRequest.getDiaVencimento());
        cartao.setDiasFechamento(cartaoRequest.getDiasFechamento());
        cartao.setConta(contaService.contaAtivaDoUsuario(cartaoRequest.getContaId()));
        cartao.setAtivo(true);
        cartao.setOrdem(cartaoRepository.maiorOrdem(usuario) + 1);
        cartao.setUsuario(usuario);

        return cartaoMapper.mapObject(cartaoRepository.save(cartao));

    }

    /**
     * Mudar vencimento ou fechamento muda a fatura das compras ainda não pagas, então
     * elas são reposicionadas. As já pagas ficam onde estavam.
     *
     * <p>Com {@code mudancaNoBanco}, a mudança foi feita no banco e vale a partir da fatura
     * que está aberta agora (pelo ciclo antigo): ela passa a fechar no novo dia, ficando
     * mais longa ou mais curta, e nada vai para uma fatura antes dela. As fechadas e as
     * parcelas ficam no mês em que estão — o banco lança uma parcela por fatura, qualquer
     * que seja o ciclo. Sem a opção, tudo o que está pendente é recalculado pela data,
     * como para corrigir um dia cadastrado errado.
     */
    @Transactional
    public CartaoResponse atualizar(Long id, CartaoRequest cartaoRequest) {

        Cartao cartao = cartaoDoUsuario(id);
        String nome = cartaoRequest.getNome().trim();
        verificaSeExisteCartao(cartao.getUsuario(), nome, id);

        Conta conta = Objects.equals(cartao.getConta().getId(), cartaoRequest.getContaId())
                ? cartao.getConta()
                : contaService.contaAtivaDoUsuario(cartaoRequest.getContaId());

        boolean mudouCiclo = !cartao.getDiaVencimento().equals(cartaoRequest.getDiaVencimento())
                || !cartao.getDiasFechamento().equals(cartaoRequest.getDiasFechamento());
        boolean peloBanco = mudouCiclo && Boolean.TRUE.equals(cartaoRequest.getMudancaNoBanco());
        YearMonth aberta = YearMonth.from(CalendarioUtil.vencimentoDaCompra(LocalDate.now(clock),
                cartao.getDiaVencimento(), cartao.getDiasFechamento()));
        int diaAnterior = cartao.getDiaVencimento();

        cartao.setNome(nome);
        cartao.setDiaVencimento(cartaoRequest.getDiaVencimento());
        cartao.setDiasFechamento(cartaoRequest.getDiasFechamento());
        cartao.setConta(conta);

        if (peloBanco) {
            if (cartao.getBancoContaId() != null) {
                // A fatura fechada que o banco ainda informa é a do ciclo antigo; até a primeira
                // no novo dia fechar, ela não pode fazer a sincronização voltar o vencimento.
                cartao.setBancoVencimento(CalendarioUtil.vencimentoNoMes(aberta.minusMonths(1), diaAnterior));
            }
            ajustarBancoInicioFatura(cartao);
            int reposicionados = reposicionarNoNovoCiclo(cartao, aberta, aberta);
            log.info("Cartão {}: ciclo mudado no banco a partir da fatura de {}; {} lançamentos reposicionados", id, aberta, reposicionados);
        } else if (mudouCiclo) {
            List<Lancamento> pendentes = lancamentoRepository.findAllByCartaoAndRealizadoFalse(cartao);
            pendentes.forEach(l -> posicionarNaFatura(l, true));
            lancamentoRepository.saveAll(pendentes);
            log.info("Cartão {}: {} lançamentos pendentes reposicionados nas faturas", id, pendentes.size());
        }

        return cartaoMapper.mapObject(cartaoRepository.save(cartao));

    }

    /**
     * O banco passou a vencer a fatura em outro dia, e a sincronização percebeu pela fatura
     * que fechou. Diferente da edição à mão, a fatura que já fechou fica como o banco a
     * fechou: só os lançamentos não pagos da fatura em aberto ({@code aberta}, já no novo
     * ciclo) em diante seguem o novo ciclo — o que pode trazer uma compra para a fatura
     * fechada, quando o banco a fechou depois, mas não para antes dela.
     */
    @Transactional
    public void mudarVencimento(Cartao cartao, int diaVencimento, YearMonth aberta) {

        cartao.setDiaVencimento(diaVencimento);
        ajustarBancoInicioFatura(cartao);
        int reposicionados = reposicionarNoNovoCiclo(cartao, aberta, aberta.minusMonths(1));
        cartaoRepository.save(cartao);
        log.info("Cartão {}: vencimento passou para o dia {}; {} lançamentos reposicionados a partir da fatura de {}",
                cartao.getId(), diaVencimento, reposicionados, aberta);

    }

    private static void ajustarBancoInicioFatura(Cartao cartao) {
        if (cartao.getBancoInicioFatura() != null) {
            cartao.setBancoInicioFatura(CalendarioUtil.vencimentoNoMes(YearMonth.from(cartao.getBancoInicioFatura()),
                    cartao.getDiaVencimento()));
        }
    }

    /**
     * Reposiciona os lançamentos não pagos quando o ciclo muda no banco, já com o novo dia
     * e fechamento no cartão. Os de faturas antes de {@code aberta} e as parcelas ficam no
     * mês em que estão, só no novo dia: o banco põe uma parcela em cada fatura, e pela data
     * a parcela de um dia antes do novo fechamento cairia um mês antes, juntando duas na
     * mesma fatura. Os demais seguem o novo ciclo pela data, mas nunca antes de
     * {@code minimo}. Fora do mês natural, ficam marcados como transferidos, para que editar
     * o lançamento não os tire de lá. Devolve quantos seguiram o novo ciclo.
     */
    private int reposicionarNoNovoCiclo(Cartao cartao, YearMonth aberta, YearMonth minimo) {

        List<Lancamento> pendentes = lancamentoRepository.findAllByCartaoAndRealizadoFalse(cartao);
        int reposicionados = 0;
        for (Lancamento lancamento : pendentes) {
            YearMonth mes = YearMonth.from(lancamento.getFatura());
            if (mes.isBefore(aberta) || lancamento.getParcelamento() != null) {
                manterNoMes(lancamento, mes);
            } else {
                posicionarNaFatura(lancamento, true);
                if (YearMonth.from(lancamento.getFatura()).isBefore(minimo)) {
                    manterNoMes(lancamento, minimo);
                }
                reposicionados++;
            }
        }
        lancamentoRepository.saveAll(pendentes);
        return reposicionados;

    }

    private void manterNoMes(Lancamento lancamento, YearMonth mes) {
        Cartao cartao = lancamento.getCartao();
        lancamento.setFatura(CalendarioUtil.vencimentoNoMes(mes, cartao.getDiaVencimento()));
        lancamento.setFaturaTransferida(!mes.equals(YearMonth.from(faturaDaCompra(cartao, lancamento))));
    }

    /**
     * Cartão desativado não recebe compras novas, mas as faturas já lançadas continuam
     * aparecendo para pagar. Despesa fixa no cartão precisa ser encerrada antes, senão
     * continuaria gerando compras nele.
     */
    @Transactional
    public CartaoResponse desativar(Long id) {

        Cartao cartao = cartaoDoUsuario(id);
        if (recorrenciaRepository.existsByCartaoAndAtivoTrue(cartao)) {
            log.error("Cartão {} tem lançamentos fixos ativos", id);
            throw new ExceptionDefault("O cartão tem despesas fixas. Encerre-as antes de desativar.");
        }
        cartao.setAtivo(false);
        return cartaoMapper.mapObject(cartaoRepository.save(cartao));

    }

    @Transactional
    public CartaoResponse ativar(Long id) {

        Cartao cartao = cartaoDoUsuario(id);
        if (!cartao.getConta().getAtivo()) {
            throw new ExceptionDefault("A conta de pagamento do cartão está desativada. Troque a conta antes.");
        }
        cartao.setAtivo(true);
        return cartaoMapper.mapObject(cartaoRepository.save(cartao));

    }

    /**
     * Põe a compra de cartão, à mão, na fatura que vence em {@code destino}. Vale qualquer
     * fatura posterior à natural da compra e também a imediatamente anterior — para quando
     * o banco fecha a fatura depois do previsto e a compra ainda entra nela. Antes disso,
     * não: a fatura fechou antes de a compra existir. Escolher a natural tira a marca de
     * transferida.
     *
     * <p>Levar para uma fatura anterior à que a compra está só vale se ela ainda não foi
     * paga: o pagamento debitou da conta o que a fatura tinha, e a compra ficaria de fora.
     */
    public void transferirParaFatura(Lancamento lancamento, YearMonth destino) {
        transferirParaFatura(lancamento, destino, YearMonth.from(faturaDaCompra(lancamento.getCartao(), lancamento)));
    }

    /**
     * Como {@link #transferirParaFatura(Lancamento, YearMonth)}, com a fatura natural já
     * calculada — para as parcelas de uma compra nova, que ainda não estão no banco para
     * {@link #faturaDaCompra} achar a primeira.
     */
    public void transferirParaFatura(Lancamento lancamento, YearMonth destino, YearMonth natural) {

        Cartao cartao = lancamento.getCartao();
        if (!aceitaFatura(natural, destino)) {
            throw new ExceptionDefault("A compra é de " + lancamento.getData().format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))
                    + " e não pode entrar numa fatura anterior à de "
                    + natural.minusMonths(1).format(DateTimeFormatter.ofPattern("MM/yyyy")) + ".");
        }
        YearMonth atual = lancamento.getFatura() == null ? natural : YearMonth.from(lancamento.getFatura());
        if (destino.isBefore(atual) && faturaPaga(cartao, destino)) {
            throw new ExceptionDefault("A fatura de " + destino.format(DateTimeFormatter.ofPattern("MM/yyyy"))
                    + " já foi paga. Estorne o pagamento dela antes de levar a compra para lá.");
        }

        lancamento.setFatura(CalendarioUtil.vencimentoNoMes(destino, cartao.getDiaVencimento()));
        lancamento.setFaturaTransferida(!destino.equals(natural));

    }

    /**
     * Põe o lançamento de cartão na fatura certa pelo ciclo atual do cartão.
     *
     * <p>Uma compra transferida continua no mês escolhido (no dia de vencimento atual),
     * desde que ele ainda seja aceito para a fatura natural da compra — se a data mudou e
     * a escolha ficou para trás, ela perde o sentido e a compra volta para a natural. Com
     * {@code manterTransferencia} falso (troca de cartão), vai sempre para a natural.
     */
    public void posicionarNaFatura(Lancamento lancamento, boolean manterTransferencia) {

        Cartao cartao = lancamento.getCartao();
        LocalDate natural = faturaDaCompra(cartao, lancamento);

        if (manterTransferencia && Boolean.TRUE.equals(lancamento.getFaturaTransferida()) && lancamento.getFatura() != null
                && !YearMonth.from(lancamento.getFatura()).equals(YearMonth.from(natural))
                && aceitaFatura(YearMonth.from(natural), YearMonth.from(lancamento.getFatura()))) {
            lancamento.setFatura(CalendarioUtil.vencimentoNoMes(YearMonth.from(lancamento.getFatura()), cartao.getDiaVencimento()));
        } else {
            lancamento.setFatura(natural);
            lancamento.setFaturaTransferida(false);
        }

    }

    /**
     * Vencimento da fatura em que o lançamento entra, pelo ciclo atual do cartão.
     *
     * <p>Uma parcela não vai pela própria data: fica tantos meses depois da fatura da
     * primeira parcela da compra quantas parcelas houver entre elas, uma por fatura, como
     * o banco faz ({@link CalendarioUtil#vencimentoDaParcela}). Pela data, a parcela que
     * cai no dia do fechamento pularia um mês e juntaria duas na fatura seguinte. Sem
     * parcela anterior no banco, vale a data.
     */
    public LocalDate faturaDaCompra(Cartao cartao, Lancamento lancamento) {

        Integer parcela = lancamento.getParcela();
        if (lancamento.getParcelamento() != null && parcela != null && parcela > 1) {
            Optional<Lancamento> primeira = lancamentoRepository.findFirstByParcelamentoOrderByParcelaAsc(lancamento.getParcelamento())
                    .filter(p -> p.getParcela() != null && p.getParcela() < parcela && p.getData() != null);
            if (primeira.isPresent()) {
                return CalendarioUtil.vencimentoDaParcela(primeira.get().getData(), parcela - primeira.get().getParcela(),
                        cartao.getDiaVencimento(), cartao.getDiasFechamento());
            }
        }
        return CalendarioUtil.vencimentoDaCompra(lancamento.getData(), cartao.getDiaVencimento(), cartao.getDiasFechamento());

    }

    /** A fatura do mês já recebeu pagamento (mesmo parcial). */
    public boolean faturaPaga(Cartao cartao, YearMonth mes) {
        return movimentacaoRepository.existsByCartaoAndFaturaBetween(cartao, mes.atDay(1), mes.atEndOfMonth());
    }

    /** Uma compra pode ir para qualquer fatura a partir da anterior à sua natural. */
    private static boolean aceitaFatura(YearMonth natural, YearMonth destino) {
        return !destino.isBefore(natural.minusMonths(1));
    }

    /**
     * Troca o cartão de lugar com o vizinho de cima ({@code deslocamento} -1) ou de baixo
     * (+1), contando também os desativados, e devolve todos na ordem nova.
     */
    @Transactional
    public List<CartaoResponse> mover(Long id, int deslocamento) {

        List<Cartao> cartoes = new ArrayList<>(cartaoRepository.findAllByUsuarioOrderByOrdemAscNomeAsc(usuario()));
        cartaoRepository.saveAll(OrdemUtil.mover(cartoes, cartaoDoUsuario(id).getId(), deslocamento));
        return retornar(false);

    }

    /** Cartão do usuário e ativo — o que se exige para lançar nele. */
    public Cartao cartaoAtivoDoUsuario(Long id) {

        Cartao cartao = cartaoDoUsuario(id);
        if (!cartao.getAtivo()) {
            throw new ExceptionDefault("O cartão " + cartao.getNome() + " está desativado.");
        }
        return cartao;

    }

    /**
     * Devolve o cartão somente se ele for do usuário autenticado. Cartão de outro usuário
     * responde "não encontrado" em vez de 403 — não revela que o id existe.
     */
    public Cartao cartaoDoUsuario(Long id) {

        return cartaoRepository.findByIdAndUsuario(id, usuario())
                .orElseThrow(() -> new ExceptionNotFound("Cartão não encontrado: " + id));

    }

    private void verificaSeExisteCartao(UUID usuario, String nome, Long idAtual) {

        cartaoRepository.findByUsuarioAndNomeIgnoreCase(usuario, nome)
                .filter(c -> !c.getId().equals(idAtual))
                .ifPresent(c -> {
                    log.error("Cartão já cadastrado {}", nome);
                    throw new ExceptionDefault("Cartão já cadastrado.");
                });

    }

    private UUID usuario() {
        return authenticationCurrentUserService.getCurrentUser().getId();
    }

}
