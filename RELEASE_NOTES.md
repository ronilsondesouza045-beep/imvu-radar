Corrige a tela preta em alguns celulares e melhora a sala publica:
- interface 100% nativa, sem WebView do aparelho (acaba a tela preta)
- abas Privada, Publica, Presente (Natal 2027) e Ajustes continuam iguais
- nomes invisiveis do IMVU agora aparecem como o nick
- sala publica: baixa o diretorio completo (~8800 salas) e varre sem parar, priorizando salas de 1-2 pessoas; se o alvo sair, volta sozinha
- respeita o limite do IMVU: para tudo (inclusive login) durante o Retry-After do 429 e retoma o lote depois; sem rajada de salas proprias no inicio do rastreio
- Baixar e instalar ignora toque duplo (evita o erro de "problema ao analisar o pacote")
