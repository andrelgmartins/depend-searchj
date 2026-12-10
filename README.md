# Depend Search

Localiza, no Oracle, as linhas que dependem de uma PK e gera arquivos para análise e carga em outra base com a mesma estrutura. Java e Python usam os mesmos parâmetros e convenções de saída. Os exemplos usam o Oracle Lab Migration, compartilhado com o Data Comparator e o Id Adjuster.

## Executar

Os comandos partem da pasta que contém este README. Rode em um terminal para informar a senha ou o código RADIUS sem eco.

**Java 21 ou superior, com Maven**

```sh
cd javacode
mvn package
java -jar target/depend-search-0.1.0.jar --config config/conexoes.json --root config/raiz-pedido.json
```

Para usar o JAR incluído no pacote, rode o mesmo comando com `depend-search-0.1.0.jar` na pasta `javacode`.

**Python 3.10 ou superior**

```sh
cd pycode
python -m pip install -r requirements.txt
python -m depend_search --config config/conexoes.json --root config/raiz-pedido.json
```

Os arquivos de conexão e de raiz ficam em `javacode/config/` e `pycode/config/`. Os JSONs de conexão incluídos usam `"output_directory": "../saida"`, relativo à pasta do JSON. Assim, o Java grava em `javacode/saida/` e o Python em `pycode/saida/`. Os dois comandos aceitam `--output pasta` para definir outro diretório.

O formato de conexão é o do Data Comparator. Os perfis `source` e `target` aceitam `dsn` ou `host`, `port` e `service_name`. O JSON da raiz informa `table` e `primaryKey`, com todas as colunas da PK. Sem `schema`, usa o esquema do perfil `source`. Para chaves grandes, valores numéricos também podem ser fornecidos como texto decimal. Datas usam texto ISO sem fuso, e RAW usa hexadecimal.

Acrescente `--verify-target` ao comando Java ou Python para consultar o perfil `target` em modo somente leitura e gerar também `INSERTS_PARCIAL__*.sql`. A consulta usa todos os valores da PK dos INSERTs geráveis, uma vez por registro distinto em cada raiz. Com a opção, o SQL de carga, limpeza e FKs usa o esquema `target.schema` para as tabelas do esquema `source.schema`. Outros esquemas mantêm seus nomes. Os SELECTs do CSV continuam apontando para a origem. Sem a opção, o programa usa apenas `source` e gera os scripts completos de carga e limpeza.

Para revisar comandos que atingem esquemas fora dos previstos, adicione ao JSON de conexão um campo como `"expected_schemas": ["IDALAB", "ESQUEMA_AUXILIAR"]`. Os nomes são normalizados para maiúsculas e comparados com o esquema da tabela no SQL gerado, após o mapeamento para o destino quando houver. Omitir o campo desativa essa revisão. Uma lista vazia sinaliza todos os esquemas.

Para RADIUS, configure `oracle_authentication` como `radius`. O Python usa Thick com Oracle Client e `oracle_config_dir`, conforme o Comparator. No Java, o padrão é Thin com RADIUS configurado na conexão JDBC. Para OCI, informe `oracle_mode: thick` e configure as bibliotecas do Oracle Client e o perfil Oracle Net. `oracle_config_dir` e, no Python, `oracle_client_lib_dir` aceitam caminhos relativos ao JSON.

### Keepalive em conexões Oracle

Se uma conexão já estabelecida cair após um período de inatividade, configure `EXPIRE_TIME` no descritor Oracle Net. O valor é em minutos. No exemplo, os dois perfis usam um intervalo de 2 minutos. [Referência do Oracle Net](https://docs.oracle.com/en/database/oracle/oracle-database/26/netrf/local-naming-parameters-in-tns-ora-file.html)

```json
{
  "source": {
    "user": "IDALAB",
    "schema": "IDALAB",
    "dsn": "(DESCRIPTION=(EXPIRE_TIME=2)(ADDRESS=(PROTOCOL=TCP)(HOST=oracle-origem.example.com)(PORT=1521))(CONNECT_DATA=(SERVICE_NAME=IDASOURCE)))"
  },
  "target": {
    "user": "IDALAB",
    "schema": "IDALAB",
    "dsn": "(DESCRIPTION=(EXPIRE_TIME=2)(ADDRESS=(PROTOCOL=TCP)(HOST=oracle-destino.example.com)(PORT=1521))(CONNECT_DATA=(SERVICE_NAME=IDATARGET)))"
  },
  "oracle_authentication": "password",
  "oracle_mode": "thin",
  "expected_schemas": ["IDALAB"],
  "output_directory": "../saida",
  "fetch_batch_size": 500
}
```

No seu `conexoes.json`, substitua `host`, `port` e `service_name` por `dsn` nos perfis em que precisar de keepalive. Preencha o descritor com os dados reais e preserve as configurações de autenticação e modo Oracle já usadas. O perfil `target` só é usado com `--verify-target`.

O keepalive atua depois que a conexão é estabelecida. Se o timeout ocorrer na abertura da conexão ou ao aguardar a resposta de uma consulta, investigue o timeout dessa etapa.

#### Heartbeat SQL do Depend Search

Se a conexão já aberta continuar caindo durante a inatividade, adicione `"heartbeat_seconds": 60` no nível principal do `conexoes.json`. A opção funciona em Java e Python. Omitir o campo ou usar `0` desativa a consulta periódica.

Cada sessão envia `SELECT 1 FROM DUAL` na própria conexão quando ela está livre e passa o intervalo sem executar uma consulta. A origem e o destino são acompanhados separadamente. O destino só é conectado com `--verify-target`. Depois de um heartbeat fora de uma busca, o programa encerra a transação antes de iniciar a próxima. Durante a busca, o heartbeat preserva a transação somente leitura.

O log registra o intervalo configurado. Uma falha aparece como `HEARTBEAT_FALHOU`, com a identificação da sessão e o erro do driver. O programa considera a sessão indisponível. Se uma busca estiver em andamento, a saída fica em `.incompleto`. Ela precisa ser iniciada novamente para usar uma nova sessão.

### Buscar várias raízes

`--root` aceita um objeto JSON para uma busca individual ou uma lista de objetos para uma busca em lote. Por exemplo, grave este conteúdo em `config/raizes.json` e passe `--root config/raizes.json` no comando da versão em uso.

```json
[
  { "table": "PEDIDO_COMPRA", "primaryKey": { "PEDI_ID_PEDIDO": 1008 } },
  { "table": "ITEM_PEDIDO", "primaryKey": { "PEDI_ID_PEDIDO": 1008, "NR_ITEM": 1 } }
]
```

O programa valida o JSON antes de conectar e solicita a credencial uma vez. As buscas seguem a ordem da lista, cada uma com sua própria transação somente leitura e pasta de saída. Se uma busca falhar, o programa registra a falha e passa à próxima. O console informa o resultado de cada raiz e, para lotes com várias entradas, exibe o total de buscas concluídas e de falhas. O código de saída é `1` se houver falha em alguma busca.

O console emite um bipe de 1 segundo ao fim de cada raiz, inclusive quando ela falha, e três bipes de 2 segundos ao encerrar o processamento. No Windows e no WSL, os tons usam o PowerShell do Windows. Em Linux, usam o comando `beep` quando disponível. Se o ambiente não conseguir emitir tons com duração definida, o programa envia o sinal sonoro padrão do terminal, cuja duração depende do terminal.

## Saída

Cada busca cria uma pasta com timestamp, esquema e tabela, como `2026-11-30_18h05m42s_123456__IDALAB.PEDIDO_COMPRA`. Se a busca falhar depois de criar a pasta, ela recebe o nome `2026-11-30_18h05m42s_123456__IDALAB.PEDIDO_COMPRA.incompleto`. Os arquivos de uma busca concluída usam apenas o timestamp após `__` nos nomes.

| Arquivo | Conteúdo |
|---|---|
| `DEPENDENCIAS__*.csv` | A primeira linha de dados é a raiz, com profundidade `0` e campos de pai e FK vazios. As demais representam vínculos distintos pai-FK-filho, com as duas PKs, profundidade, `SELECT` e `INSERT`, inclusive para chaves já ocupadas. `status_destino` registra `AUSENTE` ou `PK_EXISTENTE` para registros verificados e fica vazio nos demais. CSV UTF-8 com BOM, separado por ponto e vírgula. Os valores das chaves são listas JSON de textos em ordem da PK. |
| `CHAVES_SDO__*.csv` | Apenas com `--sdo-only`. Uma linha por INSERT do script completo, com `tabela` no formato `ESQUEMA.TABELA` usado no script, `colunas_chave` e `valores_chave` como listas JSON em ordem da PK. O arquivo contém apenas essas três colunas e fica com o cabeçalho quando não há INSERTs. CSV UTF-8 com BOM, separado por ponto e vírgula. |
| `TABELAS_SDO__*.csv` | Com geometrias habilitadas. Lista cada tabela SDO encontrada na busca uma vez, com `esquema_origem`, `tabela` e `esquema_destino`. Inclui tabelas com INSERT pendente. CSV UTF-8 com BOM, separado por ponto e vírgula. |
| `INSERTS_SELECT_SDO__*.sql` | Com geometrias habilitadas. Carga alternativa para as linhas de tabelas SDO do script completo. Usa `INSERT ... SELECT`, com a PK completa, a mesma lista de colunas e leitura direta do tipo `SDO_GEOMETRY` da tabela importada. |
| `INSERT_SELECT_TRANSFORM__*.sql` | Com geometrias habilitadas e linhas de tabelas mapeadas para a carga. Usa `INSERT ... SELECT` para carregar a tabela de destino indicada no mapeamento e reprojetar as geometrias para o SRID `1000306`. |
| `INSERTS__*.sql` | Lote completo, com um comando por registro distinto com INSERT disponível, incluindo a raiz e as chaves já ocupadas. Preserva os IDs da origem. Um CLOB com conteúdo usa um bloco PL/SQL. |
| `INSERTS_PARCIAL__*.sql` | Com `--verify-target`, contém apenas os INSERTs cujas PKs estavam ausentes no momento da consulta. |
| `DELETES__*.sql` | Um DELETE por PK completa do lote de `INSERTS__*.sql`, incluindo a raiz e as chaves já ocupadas. Coloca filhos antes dos pais conforme os vínculos exportados e sinaliza ciclos. O arquivo não inclui `COMMIT`. |
| `DESABILITAR_FKS__*.sql` | Desabilita as FKs habilitadas nas tabelas que recebem inserts, incluindo as que apontam para tabelas fora da exportação. |
| `RESTAURAR_FKS__*.sql` | Restaura as mesmas FKs com `ENABLE VALIDATE` ou `ENABLE NOVALIDATE`, de acordo com a origem. |
| `ESQUEMAS_NAO_PREVISTOS__*.sql` | Criado quando algum comando atinge uma tabela fora de `expected_schemas`. Reúne cópias comentadas dos comandos, identificadas pelo arquivo de origem e pela tabela. Aplica-se ao INSERT completo, ao parcial, ao DELETE e aos dois scripts de FKs. Os comandos continuam disponíveis nos respectivos arquivos. O log registra `ESQUEMA_NAO_PREVISTO` por tabela e tipo de script. |
| `LOG__*.txt` | Início, raiz, tabelas ignoradas por falta de PK, contagem de registros incluindo a raiz, contagem de vínculos, profundidade máxima e eventual erro. Pastas terminadas em `.incompleto` contêm os arquivos parciais de execuções com erro. |

A busca segue FKs declaradas que apontam para PKs e inclui FKs desabilitadas. Pareia colunas compostas pela posição no dicionário e considera os esquemas visíveis para a conta. Uma tabela filha sem PK é registrada e fica fora da travessia. A busca usa uma sessão somente leitura e considera profundidade como a menor distância até o pai mais um salto pela FK registrada. Cada registro é expandido uma vez. Em ciclos, o CSV preserva o vínculo que fecha o ciclo. Quando ele aponta para a raiz, seu `INSERT` aparece apenas na linha de profundidade `0`.

## Aplicar no destino

Para limpar e recarregar o lote, revise as chaves em `DELETES__*.sql` e use o `INSERTS__*.sql` completo após a limpeza. Uma chave ocupada pode pertencer a outro registro. Revise também FKs do destino, inclusive referências de registros de fora do lote e regras de exclusão em cascata.

Para carregar apenas chaves ausentes, use `INSERTS_PARCIAL__*.sql` no passo 2. Consulte as ocorrências de `PK_EXISTENTE` no log antes da carga. Uma colisão na chave de um pai pode ligar filhos novos a um registro diferente no destino.

1. Revise o `INSERTS__*.sql` e ajuste tanto os IDs das PKs quanto as referências de FK correspondentes. Verifique conflitos de chave para a raiz e seus dependentes, além das referências a pais fora da exportação que precisam existir no destino. Os scripts de FK usam o estado da origem como referência. Se algum estado foi alterado no destino, revise os dois scripts de FK.
2. No SQL*Plus ou SQLcl conectado ao destino, execute `@DESABILITAR_FKS__<timestamp>.sql`, depois `@INSERTS__<timestamp>.sql`. Desabilitar FKs permite carregar os registros em qualquer ordem quanto a esses vínculos.
3. Confira a carga e execute `COMMIT` ou `ROLLBACK` antes de rodar `@RESTAURAR_FKS__<timestamp>.sql`. A restauração em modo `VALIDATE` exige que os pais referenciados existam. O Oracle confirma implicitamente transações ao executar DDL, e uma falha em um DDL deixa aplicados os DDLs anteriores.

Para executar um `SELECT` copiado do CSV em SQL*Plus ou SQLcl, use as configurações de sessão dos scripts gerados, incluindo `SET DEFINE OFF` para chaves que contêm `&`. Use um cliente configurado para UTF-8.

Para `MDSYS.SDO_GEOMETRY`, o `SELECT` do CSV devolve a coluna com o mesmo nome como um `CLOB` no formato JSON do Oracle Spatial, gerado por `SDO_UTIL.TO_JSON`. O `INSERT` incorpora esse JSON em um `CLOB` temporário e o converte de volta para `SDO_GEOMETRY` com `SDO_UTIL.FROM_JSON`. A mesma conversão vale para a raiz e para os dependentes. Um valor de geometria nulo permanece `NULL`. A conversão do Oracle pode arredondar coordenadas com alta precisão decimal.

A exportação de geometrias vem habilitada por padrão. Passe `--sdo` para habilitá-la explicitamente ou `--no-sdo` para omitir as colunas `SDO_GEOMETRY`. A opção vale para todas as raízes da chamada. Com `--no-sdo`, a busca continua pelas mesmas dependências e o log registra as colunas omitidas como `COLUNA_SDO_IGNORADA`. O `SELECT` do CSV e o script de carga omitem essas colunas. Se uma geometria for obrigatória e não tiver valor padrão, o registro fica com `INSERT_PENDENTE` e a travessia continua.

Use `--sdo-only` para gerar os INSERTs e DELETEs somente para tabelas com pelo menos uma coluna `MDSYS.SDO_GEOMETRY`. O filtro é por tabela e inclui registros cuja geometria é nula. Cada INSERT gerável mantém as demais colunas da linha que o programa já exporta. A opção funciona em Java e Python e é mutuamente exclusiva com `--sdo` e `--no-sdo`.

A travessia e o CSV continuam mostrando a raiz e todos os vínculos encontrados. Nas tabelas sem geometria, o CSV mantém o `SELECT` e deixa `sql_insert` e `status_destino` vazios. Com `--verify-target`, o script parcial verifica apenas as chaves com INSERT gerado. Os scripts de FK acompanham as tabelas incluídas na carga. Registros de tabelas excluídas que sejam referenciados pela carga precisam existir no destino. O log informa quantos registros foram exportados em `SDO_ONLY`.

Use `TABELAS_SDO__*.csv` para solicitar a exportação e a importação das tabelas SDO em um esquema separado no banco de destino. Em `INSERTS_SELECT_SDO__*.sql`, substitua cada marcador como `{{ORIGEM.IDALAB}}` pelo nome do esquema em que as tabelas daquela origem foram importadas. As tabelas que recebem a carga usam os mesmos nomes qualificados de `INSERTS__*.sql`, inclusive o mapeamento com `--verify-target`. Execute o script no banco de destino em substituição aos INSERTs das mesmas linhas. Revise as colisões de PK como no lote completo e confirme que todas as chaves do lote estão na cópia importada.

### Carga espacial com reprojeção

Para gerar também `INSERT_SELECT_TRANSFORM__*.sql`, coloque `mapeamento_transform.json` ao lado do arquivo passado em `--config`. O formato é o mesmo em Java e Python. Inclua um objeto por coluna de geometria a renomear e use nomes de tabela qualificados.

```json
[
  {
    "tab_source": "ORIGEM.TRECHO",
    "col_source": "SD_ORIGEM",
    "tab_destination": "DESTINO.TRECHO_NOVO",
    "col_destination": "SD_DESTINO"
  }
]
```

Em cada tabela mapeada, os IDs mantêm o nome e o `WHERE` usa a PK completa da origem. O tipo `MDSYS.SDO_GEOMETRY` identifica todas as colunas a reprojetar, inclusive as de mesmo nome. O arquivo é criado quando há comandos de tabelas mapeadas. Os nomes mapeados valem apenas para esse arquivo.

Substitua os marcadores `{{ORIGEM.ESQUEMA}}` pelos esquemas das tabelas importadas e execute o arquivo no banco de destino em substituição aos INSERTs das mesmas linhas. O SRID `1000306` precisa estar cadastrado nesse banco. O script preserva geometrias nulas e geometrias que já estão no SRID de destino. Para uma geometria preenchida com `SDO_SRID` nulo, o script registra tabela, chave e colunas na saída do SQL*Plus ou SQLcl, pula o registro e segue a carga.

O gerador também suporta CLOB, RAW, DATE e TIMESTAMP sem fuso. Colunas virtuais são calculadas pelo destino. Para uma coluna de outro tipo sem suporte, o log registra `COLUNA_SEM_SUPORTE` e o `INSERT` omite a coluna se ela aceitar nulo ou tiver valor padrão. A carga usa o valor padrão do destino, ou nulo na ausência dele.

Se a coluna for obrigatória e não tiver valor padrão, ou se o `INSERT` não puder preservar uma coluna `IDENTITY GENERATED ALWAYS` ou um nulo com `DEFAULT ON NULL`, o log registra `INSERT_PENDENTE` com a PK. O CSV mantém o vínculo e o `SELECT`, com `sql_insert` vazio. A busca continua pelos dependentes desse registro. Antes de aplicar a carga, resolva os registros pendentes no destino para que seus dependentes tenham as referências necessárias.

Uma tabela filha cuja PK tenha tipo sem suporte é registrada como `PK_SEM_SUPORTE` e fica fora da travessia. Se a PK da própria raiz tiver tipo sem suporte, a busca termina com erro. As consultas são feitas por registro pai e FK, e o tamanho da saída cresce com o número de vínculos e o conteúdo dos registros.

## Laboratório compartilhado

Suba o projeto **Oracle Lab Migration** e espere o serviço Oracle ficar saudável. O exemplo conecta como `IDALAB` a `127.0.0.1:1521/IDASOURCE`. O destino é `IDATARGET`, com o mesmo esquema. Para compartilhar a configuração do laboratório, passe o caminho do `conexoes-comparator.json` em `--config`. Para gravar os resultados na pasta da versão em uso, passe também `--output saida` ao executar de `javacode` ou `pycode`.

Na carga inicial do laboratório, antes de rodar o Id Adjuster:

| Arquivo em `config/` | Raiz | Registros | Vínculos | Maior profundidade |
|---|---|---:|---:|---:|
| `raiz-pedido.json` | `PEDIDO_COMPRA(1008)` | 31 | 34 | 4 |
| `raiz-item-pedido.json` | `ITEM_PEDIDO(1008, 1)` | 11 | 10 | 3 |

Na busca pelo pedido, os quatro registros de `ITEM_RECEBIMENTO` aparecem duas vezes no CSV, pela FK de `ITEM_PEDIDO` e pela FK de `RECEBIMENTO`. Cada um tem um único comando em `INSERTS__*.sql`. Com as FKs do laboratório habilitadas, cada um dos dois scripts de FK do pedido contém 15 comandos, incluindo a FK do próprio pedido para o fornecedor.

Depois de aplicar na origem o deslocamento de `100000` do roteiro do Id Adjuster, use `raiz-pedido-apos-ajuste.json`, com a chave `101008`. Para repetir a busca pela chave composta, use `PEDI_ID_PEDIDO = 101008` e `NR_ITEM = 1`. O deslocamento preserva os vínculos, portanto as contagens esperadas são as mesmas.

Na carga inicial, a chave `1008` em `IDATARGET` pertence a outro pedido, de código `T-PC-8`. Para testar a carga completa após o ajuste, garanta que o pedido `101008` e os seus descendentes estejam ausentes no destino e que os pais referenciados fora da exportação já existam lá. Aplicar toda a saída da segunda comparação antes desse teste já carregaria esses registros.
