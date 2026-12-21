from mercurial import registrar
cmdtable={}
command=registrar.command(cmdtable)
@command(b'xcommit',[(b'',b'xk',[],b'k=v')],b'hg xcommit MSG')
def xcommit(ui,repo,msg,**opts):
    extra={}
    for kv in opts['xk']:
        k,v=kv.split(b'=',1); extra[k]=v
    with repo.wlock(), repo.lock():
        n=repo.commit(text=msg,user=b'u',date=b'0 0',extra=extra)
    ui.write(b'%s\n' % repo[n].hex())
