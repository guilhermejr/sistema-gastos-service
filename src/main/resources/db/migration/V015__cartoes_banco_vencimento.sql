-- Vencimento da última fatura fechada que o banco informou (creditData.balanceDueDate) e que
-- a sincronização já levou em conta. Enquanto o banco repetir a fatura desse mês, o dia de
-- vencimento do cartão não é mexido — senão a troca feita à mão, antes de a primeira fatura
-- no novo dia fechar, seria desfeita pela fatura antiga que o banco ainda informa.
alter table cartoes add column banco_vencimento date;
