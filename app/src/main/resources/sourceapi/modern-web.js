/* Per-invocation host APIs. This is deliberately a bounded HTTP/byte-stream subset of the Web APIs. */
(function(g, host) {
    'use strict';
    var MAX_BYTES = 8 * 1024 * 1024;
    function fail(message, name) { var e = new Error(message); e.name = name || 'TypeError'; return e; }
    function own(o, k) { return Object.prototype.hasOwnProperty.call(o, k); }
    function def(o, k, get, set) { Object.defineProperty(o, k, {enumerable:true, get:get, set:set}); }
    function iterator(items) {
        var n = 0, it = {next:function(){return n < items.length ? {value:items[n++],done:false} : {done:true};}};
        it[Symbol.iterator] = function(){return this;}; return it;
    }
    if (!Symbol.asyncIterator) Object.defineProperty(Symbol, 'asyncIterator', {value:Symbol('asyncIterator')});

    // Observe rejections without sharing the engine's process-wide rejection tracker across sources.
    var NativePromise = g.Promise, nativeThen = NativePromise.prototype.then;
    var records = [], tracked = 0;
    function watch(p) {
        if (own(p, '__legadoPromise')) return p;
        if (++tracked > 65536) throw fail('Promise allocation budget exceeded', 'RangeError');
        var r = {handled:false, rejected:false, reason:null};
        Object.defineProperty(p, '__legadoPromise', {value:r});
        nativeThen.call(p, function(){}, function(reason){
            r.rejected = true; r.reason = reason;
            if (!r.handled) records.push(r);
        });
        return p;
    }
    function Promise(executor) {
        if (!(this instanceof Promise)) throw fail('Promise requires new');
        return watch(new NativePromise(executor));
    }
    Promise.prototype = NativePromise.prototype;
    Promise.prototype.then = function(onValue, onError) {
        if (own(this, '__legadoPromise')) this.__legadoPromise.handled = true;
        return watch(nativeThen.call(this, onValue, onError));
    };
    Promise.resolve = function(value) {
        if (value && own(value, '__legadoPromise')) return value;
        return new Promise(function(resolve){resolve(value);});
    };
    Promise.reject = function(reason) {return new Promise(function(_,reject){reject(reason);});};
    ['all','race','allSettled','any'].forEach(function(key){
        if (typeof NativePromise[key] === 'function') Promise[key] = function(values){return watch(NativePromise[key].call(Promise, values));};
    });
    g.Promise = Promise;
    g.__legadoFlushRejections = function() {
        var pending = records; records = [];
        pending.forEach(function(r){if (!r.handled) host.unhandled(String(r.reason)+(r.reason&&r.reason.stack?'\n'+r.reason.stack:''));});
    };

    function AbortSignal() { this.aborted=false; this.reason=undefined; this._listeners=[]; this.onabort=null; }
    AbortSignal.prototype.addEventListener = function(type, fn, opts) {
        if (type !== 'abort' || typeof fn !== 'function') return;
        if (!this._listeners.some(function(r){return r.fn===fn;})) this._listeners.push({fn:fn,once:!!(opts&&opts.once)});
    };
    AbortSignal.prototype.removeEventListener = function(type, fn) {
        if (type==='abort') this._listeners=this._listeners.filter(function(r){return r.fn!==fn;});
    };
    AbortSignal.prototype.throwIfAborted = function(){if(this.aborted) throw this.reason;};
    function abort(signal, reason) {
        if(signal.aborted) return;
        signal.aborted=true; signal.reason=reason===undefined?fail('Operation aborted','AbortError'):reason;
        var list=signal._listeners.slice();
        list.forEach(function(r){if(r.once) signal.removeEventListener('abort',r.fn);});
        if(typeof signal.onabort==='function') list.push({fn:signal.onabort});
        var event={type:'abort',target:signal};
        list.forEach(function(r){try{r.fn.call(signal,event);}catch(e){host.unhandled(String(e)+(e&&e.stack?'\n'+e.stack:''));}});
    }
    function AbortController(){this.signal=new AbortSignal();}
    AbortController.prototype.abort=function(reason){abort(this.signal,reason);};
    AbortSignal.abort=function(reason){var c=new AbortController();c.abort(reason);return c.signal;};
    AbortSignal.timeout=function(ms){var c=new AbortController();setTimeout(function(){c.abort(fail('Operation timed out','TimeoutError'));},ms);return c.signal;};
    AbortSignal.any=function(signals){
        var c=new AbortController(), clean=[];
        Array.from(signals).some(function(s){
            if(!(s instanceof AbortSignal)) throw fail('Expected AbortSignal');
            if(s.aborted){c.abort(s.reason);return true;}
            var fn=function(){c.abort(s.reason);};s.addEventListener('abort',fn,{once:true});
            clean.push(function(){s.removeEventListener('abort',fn);});return false;
        });
        function cleanup(){clean.forEach(function(fn){fn();});}
        c.signal.addEventListener('abort',cleanup,{once:true});if(c.signal.aborted)cleanup();return c.signal;
    };
    g.AbortSignal=AbortSignal;g.AbortController=AbortController;

    function Headers(init){
        this._data=Object.create(null);
        var self=this;
        if(init instanceof Headers)init.forEach(function(v,k){self.append(k,v);});
        else if(init && typeof init[Symbol.iterator]==='function')Array.from(init).forEach(function(pair){if(pair.length!==2)throw fail('Expected header pair');self.append(pair[0],pair[1]);});
        else if(init)Object.keys(init).forEach(function(k){self.append(k,init[k]);});
    }
    function headerName(name){name=String(name).toLowerCase();if(!/^[!#$%&'*+.^_`|~0-9a-z-]+$/.test(name))throw fail('Invalid header name');return name;}
    function headerValue(value){value=String(value).replace(/^[\t ]+|[\t ]+$/g,'');if(/[\r\n\0]/.test(value))throw fail('Invalid header value');return value;}
    Headers.prototype.append=function(k,v){k=headerName(k);v=headerValue(v);if(own(this._data,k))this._data[k]+=', '+v;else this._data[k]=v;};
    Headers.prototype.set=function(k,v){this._data[headerName(k)]=headerValue(v);};
    Headers.prototype.get=function(k){k=headerName(k);return own(this._data,k)?this._data[k]:null;};
    Headers.prototype.has=function(k){return own(this._data,headerName(k));};
    Headers.prototype.delete=function(k){delete this._data[headerName(k)];};
    Headers.prototype.forEach=function(fn,self){var h=this;Object.keys(h._data).sort().forEach(function(k){fn.call(self,h._data[k],k,h);});};
    Headers.prototype.entries=function(){var a=[];this.forEach(function(v,k){a.push([k,v]);});return iterator(a);};
    Headers.prototype.keys=function(){return iterator(Object.keys(this._data).sort());};
    Headers.prototype.values=function(){var a=[];this.forEach(function(v){a.push(v);});return iterator(a);};
    Headers.prototype[Symbol.iterator]=Headers.prototype.entries;g.Headers=Headers;

    function URLSearchParams(init, changed){
        this._pairs=[];this._changed=changed||function(){};
        var self=this;
        if(init instanceof URLSearchParams)this._pairs=init._pairs.map(function(p){return p.slice();});
        else if(typeof init==='string')this._parse(init);
        else if(init&&typeof init[Symbol.iterator]==='function')Array.from(init).forEach(function(p){if(p.length!==2)throw fail('Expected query pair');self.append(p[0],p[1]);});
        else if(init)Object.keys(init).forEach(function(k){self.append(k,init[k]);});
    }
    URLSearchParams.prototype._parse=function(text){this._pairs=[];var self=this;String(text).replace(/^\?/,'').split('&').forEach(function(row){if(!row)return;var n=row.indexOf('=');self._pairs.push([host.formDecode(n<0?row:row.slice(0,n)),host.formDecode(n<0?'':row.slice(n+1))]);});};
    URLSearchParams.prototype.append=function(k,v){this._pairs.push([String(k),String(v)]);this._changed();};
    URLSearchParams.prototype.set=function(k,v){k=String(k);v=String(v);var found=false;this._pairs=this._pairs.filter(function(p){if(p[0]!==k)return true;if(found)return false;found=true;p[1]=v;return true;});if(!found)this._pairs.push([k,v]);this._changed();};
    URLSearchParams.prototype.get=function(k){k=String(k);for(var i=0;i<this._pairs.length;i++)if(this._pairs[i][0]===k)return this._pairs[i][1];return null;};
    URLSearchParams.prototype.getAll=function(k){k=String(k);return this._pairs.filter(function(p){return p[0]===k;}).map(function(p){return p[1];});};
    URLSearchParams.prototype.has=function(k,v){k=String(k);var check=arguments.length>1;return this._pairs.some(function(p){return p[0]===k&&(!check||p[1]===String(v));});};
    URLSearchParams.prototype.delete=function(k,v){k=String(k);var check=arguments.length>1;this._pairs=this._pairs.filter(function(p){return p[0]!==k||(check&&p[1]!==String(v));});this._changed();};
    URLSearchParams.prototype.sort=function(){this._pairs=this._pairs.map(function(p,i){return {p:p,i:i};}).sort(function(a,b){return a.p[0]<b.p[0]?-1:a.p[0]>b.p[0]?1:a.i-b.i;}).map(function(r){return r.p;});this._changed();};
    URLSearchParams.prototype.toString=function(){return this._pairs.map(function(p){return host.formEncode(p[0])+'='+host.formEncode(p[1]);}).join('&');};
    URLSearchParams.prototype.forEach=function(fn,self){for(var i=0;i<this._pairs.length;i++)fn.call(self,this._pairs[i][1],this._pairs[i][0],this);};
    URLSearchParams.prototype.entries=function(){return iterator(this._pairs.map(function(p){return p.slice();}));};
    URLSearchParams.prototype.keys=function(){return iterator(this._pairs.map(function(p){return p[0];}));};
    URLSearchParams.prototype.values=function(){return iterator(this._pairs.map(function(p){return p[1];}));};
    URLSearchParams.prototype[Symbol.iterator]=URLSearchParams.prototype.entries;
    def(URLSearchParams.prototype,'size',function(){return this._pairs.length;});
    var multipartSequence=0;
    function multipartName(name){
        if(/[\r\n\0]/.test(name))throw fail('FormData field names cannot contain CR, LF or NUL');
        return name.replace(/\\/g,'\\\\').replace(/"/g,'\\"');
    }
    function FormData(init){
        this._pairs=[];
        var self=this;
        if(init instanceof FormData)this._pairs=init._pairs.map(function(p){return p.slice();});
        else if(init!==undefined&&init!==null){
            if(typeof init[Symbol.iterator]!=='function')throw fail('FormData initializer must be iterable');
            Array.from(init).forEach(function(pair){if(!pair||pair.length!==2)throw fail('Expected form field pair');self.append(pair[0],pair[1]);});
        }
    }
    FormData.prototype.append=function(name,value){name=String(name);multipartName(name);this._pairs.push([name,String(value)]);};
    FormData.prototype.set=function(name,value){name=String(name);multipartName(name);value=String(value);var found=false;this._pairs=this._pairs.filter(function(p){if(p[0]!==name)return true;if(found)return false;found=true;p[1]=value;return true;});if(!found)this._pairs.push([name,value]);};
    FormData.prototype.get=function(name){name=String(name);for(var i=0;i<this._pairs.length;i++)if(this._pairs[i][0]===name)return this._pairs[i][1];return null;};
    FormData.prototype.getAll=function(name){name=String(name);return this._pairs.filter(function(p){return p[0]===name;}).map(function(p){return p[1];});};
    FormData.prototype.has=function(name){name=String(name);return this._pairs.some(function(p){return p[0]===name;});};
    FormData.prototype.delete=function(name){name=String(name);this._pairs=this._pairs.filter(function(p){return p[0]!==name;});};
    FormData.prototype.forEach=function(fn,self){for(var i=0;i<this._pairs.length;i++)fn.call(self,this._pairs[i][1],this._pairs[i][0],this);};
    FormData.prototype.entries=function(){return iterator(this._pairs.map(function(p){return p.slice();}));};
    FormData.prototype.keys=function(){return iterator(this._pairs.map(function(p){return p[0];}));};
    FormData.prototype.values=function(){return iterator(this._pairs.map(function(p){return p[1];}));};
    FormData.prototype[Symbol.iterator]=FormData.prototype.entries;
    FormData.prototype._serialize=function(){
        var boundary,body;
        do{
            multipartSequence++;
            boundary='----LegadoFormBoundary'+Date.now().toString(36)+multipartSequence.toString(36)+Math.random().toString(36).slice(2);
            body=this._pairs.map(function(p){return '--'+boundary+'\r\nContent-Disposition: form-data; name="'+multipartName(p[0])+'"\r\n\r\n'+p[1]+'\r\n';}).join('')+'--'+boundary+'--\r\n';
        }while(body.indexOf(boundary)>=0&&this._pairs.some(function(p){return p[1].indexOf(boundary)>=0;}));
        var bytes=new TextEncoder().encode(body);
        if(bytes.length>MAX_BYTES)throw fail('Request body exceeds 8 MiB','RangeError');
        return {boundary:boundary,bytes:bytes};
    };
    g.FormData=FormData;
    function URL(input,base){
        this._url=host.url(String(input),base===undefined?null:String(base));var self=this;
        this.searchParams=new URLSearchParams(this._url.search,function(){var q=self.searchParams.toString();self._set('search',q?'?'+q:'');});
    }
    URL.prototype._set=function(key,value){
        var old=this._url, text=String(value);
        if(key==='href')this._url=host.url(text,null);
        else this._url=host.url(host.urlSet(old.href,key,text),null);
        if(this.searchParams)this.searchParams._parse(this._url.search);
    };
    ['href','protocol','host','hostname','port','pathname','search','hash','username','password'].forEach(function(key){def(URL.prototype,key,function(){return this._url[key];},function(v){this._set(key,v);});});
    def(URL.prototype,'origin',function(){return this._url.origin;});
    URL.prototype.toString=URL.prototype.toJSON=function(){return this.href;};
    URL.canParse=function(input,base){try{new URL(input,base);return true;}catch(_){return false;}};
    URL.parse=function(input,base){try{return new URL(input,base);}catch(_){return null;}};
    g.URL=URL;g.URLSearchParams=URLSearchParams;

    function TextEncoder(){}
    def(TextEncoder.prototype,'encoding',function(){return 'utf-8';});
    TextEncoder.prototype.encode=function(text){return host.encode(text===undefined?'':String(text));};
    TextEncoder.prototype.encodeInto=function(text,dest){
        if(!(dest instanceof Uint8Array))throw fail('encodeInto needs Uint8Array');
        text=String(text);var read=0,written=0;
        while(read<text.length){var size=1,c=text.charCodeAt(read);if(c>=0xD800&&c<=0xDBFF&&read+1<text.length){var d=text.charCodeAt(read+1);if(d>=0xDC00&&d<=0xDFFF)size=2;}
            var bytes=host.encode(text.slice(read,read+size));if(written+bytes.length>dest.length)break;dest.set(bytes,written);written+=bytes.length;read+=size;}
        return {read:read,written:written};
    };
    function TextDecoder(label,opts){opts=opts||{};this._native=host.decoder(label===undefined?'utf-8':String(label),opts);this.encoding=this._native.encoding;this.fatal=!!opts.fatal;this.ignoreBOM=!!opts.ignoreBOM;}
    TextDecoder.prototype.decode=function(input,opts){return this._native.decode(input===undefined?null:input,!!(opts&&opts.stream));};
    g.TextEncoder=TextEncoder;g.TextDecoder=TextDecoder;

    function ReadableStream(source){
        source=source||{};var self=this;this.locked=false;this._source=source;this._queue=[];this._size=0;this._waiting=[];this._closed=false;this._error=null;this._errored=false;this._pulling=false;this._used=false;
        this._controller={
            enqueue:function(chunk){if(self._closed||self._errored)throw fail('Stream is closed');if(!(chunk instanceof Uint8Array))throw fail('Only Uint8Array chunks are supported');
                var copy=new Uint8Array(chunk);if(self._waiting.length){self._waiting.shift().resolve({value:copy,done:false});}else{if(self._size+copy.length>MAX_BYTES)throw fail('Stream queue exceeds 8 MiB','RangeError');self._queue.push(copy);self._size+=copy.length;}},
            close:function(){if(self._closed)return;self._closed=true;self._finish();},
            error:function(e){if(self._errored||self._closed)return;self._errored=true;self._error=e;self._queue=[];self._size=0;self._finish();}
        };
        def(this._controller,'desiredSize',function(){return self._closed||self._errored?null:Math.max(0,1-self._queue.length);});
        this._ready=Promise.resolve().then(function(){if(source.start)return source.start(self._controller);}).catch(function(e){self._controller.error(e);});
    }
    ReadableStream.prototype._finish=function(){if(this._reader){if(this._errored)this._reader.reject(this._error);else if(this._closed&&!this._queue.length)this._reader.resolve();}while(this._waiting.length&&(this._errored||this._queue.length===0&&this._closed)){var w=this._waiting.shift();if(this._errored)w.reject(this._error);else w.resolve({done:true,value:undefined});}};
    ReadableStream.prototype._pump=function(){
        var self=this;if(self._pulling||self._closed||self._errored||!self._waiting.length||!self._source.pull)return;
        self._pulling=true;self._ready.then(function(){if(!self._closed&&!self._errored)return self._source.pull(self._controller);}).then(function(){self._pulling=false;self._finish();if(self._waiting.length&&!self._closed&&!self._errored)self._pump();},function(e){self._pulling=false;self._controller.error(e);});
    };
    ReadableStream.prototype.getReader=function(options){
        if(this.locked)throw fail('Stream is locked');if(options&&options.mode)throw fail('BYOB readers are not supported');
        this.locked=true;var stream=this,released=false,pending=0,closeResolve,closeReject;
        var closed=new Promise(function(resolve,reject){closeResolve=resolve;closeReject=reject;});closed.catch(function(){});
        function valid(){if(released)throw fail('Reader lock released');}
        var reader={closed:closed,read:function(){
            try{valid();if(pending)throw fail('Concurrent reader.read() is unsupported');}catch(e){return Promise.reject(e);}stream._used=true;if(stream._onUse)stream._onUse();
            if(stream._errored){closeReject(stream._error);return Promise.reject(stream._error);}
            if(stream._queue.length){var chunk=stream._queue.shift();stream._size-=chunk.length;stream._finish();return Promise.resolve({value:chunk,done:false});}
            if(stream._closed){closeResolve();return Promise.resolve({done:true,value:undefined});}
            pending++;return new Promise(function(resolve,reject){stream._waiting.push({resolve:function(v){pending--;if(v.done)closeResolve();resolve(v);},reject:function(e){pending--;closeReject(e);reject(e);}});stream._pump();});
        },cancel:function(reason){valid();closeResolve();return stream._cancel(reason);},releaseLock:function(){valid();if(pending)throw fail('Cannot release a reader with pending reads');released=true;stream.locked=false;stream._reader=null;closeReject(fail('Reader lock released'));}};
        stream._reader={resolve:closeResolve,reject:closeReject};stream._finish();return reader;
    };
    ReadableStream.prototype._cancel=function(reason){this._queue=[];this._size=0;this._closed=true;this._finish();try{return Promise.resolve(this._source.cancel&&this._source.cancel(reason));}catch(e){return Promise.reject(e);}};
    ReadableStream.prototype.cancel=function(reason){if(this.locked)return Promise.reject(fail('Stream is locked'));return this._cancel(reason);};
    ReadableStream.prototype.values=function(options){var reader=this.getReader(),done=false,it={next:function(){return reader.read().then(function(r){if(r.done&&!done){done=true;reader.releaseLock();}return r;},function(e){if(!done){done=true;reader.releaseLock();}throw e;});},return:function(){if(done)return Promise.resolve({done:true});done=true;return Promise.resolve(options&&options.preventCancel?undefined:reader.cancel()).then(function(){reader.releaseLock();return {done:true};});}};it[Symbol.asyncIterator]=function(){return this;};return it;};
    ReadableStream.prototype[Symbol.asyncIterator]=ReadableStream.prototype.values;g.ReadableStream=ReadableStream;

    function bytesOf(value){if(value===null||value===undefined)return null;if(value instanceof URLSearchParams)return new TextEncoder().encode(value.toString());if(typeof value==='string')return new TextEncoder().encode(value);if(value instanceof ArrayBuffer)return new Uint8Array(value.slice(0));if(ArrayBuffer.isView(value))return new Uint8Array(new Uint8Array(value.buffer,value.byteOffset,value.byteLength));throw fail('Body must be text, URLSearchParams, ArrayBuffer or an ArrayBuffer view');}
    function Response(body,init){
        init=init||{};this.status=init.status===undefined?200:Number(init.status);if(this.status<200||this.status>599||this.status%1)throw fail('Invalid response status','RangeError');
        this.statusText=init.statusText||'';this.headers=new Headers(init.headers);this.url='';this.redirected=false;this.type='default';this.bodyUsed=false;
        var bytes=bytesOf(body);if(bytes&&[204,205,304].indexOf(this.status)>=0)throw fail('Status cannot have a response body');
        if(typeof body==='string'&&!this.headers.has('content-type'))this.headers.set('content-type','text/plain;charset=UTF-8');
        this._buffer=bytes;var self=this;this.body=bytes?new ReadableStream({start:function(c){c.enqueue(bytes);c.close();}}):null;
        if(this.body)this.body._onUse=function(){self.bodyUsed=true;};
    }
    def(Response.prototype,'ok',function(){return this.status>=200&&this.status<300;});
    Response.prototype._consume=function(){
        var self=this;if(self.bodyUsed||self.body&&self.body.locked)return Promise.reject(fail('Response body already used or locked'));
        self.bodyUsed=true;if(!self.body)return Promise.resolve(new Uint8Array(0));
        var reader=self.body.getReader(),chunks=[],size=0;
        function next(){return reader.read().then(function(r){if(r.done){var all=new Uint8Array(size),offset=0;chunks.forEach(function(b){all.set(b,offset);offset+=b.length;});reader.releaseLock();return all;}
            size+=r.value.length;if(size>MAX_BYTES){reader.cancel();throw fail('Response exceeds 8 MiB','RangeError');}chunks.push(r.value);return next();});}
        return next().catch(function(e){try{reader.releaseLock();}catch(_){}throw e;});
    };
    Response.prototype.bytes=function(){return this._consume();};
    Response.prototype.arrayBuffer=function(){return this._consume().then(function(b){return b.buffer;});};
    Response.prototype.text=function(){return this._consume().then(function(b){return new TextDecoder().decode(b);});};
    Response.prototype.json=function(){return this.text().then(JSON.parse);};
    Response.prototype.clone=function(){if(this.bodyUsed||this.body&&this.body.locked)throw fail('Response body already used or locked');if(this.body&&!this._buffer)throw fail('Cloning a live response stream is unsupported');var copy=new Response(this._buffer,{status:this.status,statusText:this.statusText,headers:this.headers});copy.url=this.url;copy.redirected=this.redirected;return copy;};
    Response.json=function(data,init){init=init||{};var h=new Headers(init.headers);if(!h.has('content-type'))h.set('content-type','application/json');return new Response(JSON.stringify(data),{status:init.status,statusText:init.statusText,headers:h});};
    g.Response=Response;
    function Request(input,init){init=init||{};var old=input instanceof Request?input:null;this.url=String(old?old.url:input);this.method=String(init.method||old&&old.method||'GET').toUpperCase();this.headers=new Headers(init.headers===undefined&&old?old.headers:init.headers);this.body=init.body===undefined&&old?old.body:init.body;this.signal=init.signal===undefined&&old?old.signal:init.signal;this.redirect=init.redirect||old&&old.redirect||'follow';this.legado=init.legado||old&&old.legado||{};}
    g.Request=Request;
    g.fetch=function(input,init){
        try {
            var req=new Request(input,init),signal=req.signal;
            if(signal&&!(signal instanceof AbortSignal))throw fail('Expected AbortSignal');if(signal)signal.throwIfAborted();
            if(['follow','manual','error'].indexOf(req.redirect)<0)throw fail('Invalid redirect mode');
            var multipart=req.body instanceof FormData?req.body._serialize():null;
            var body=multipart?multipart.bytes:bytesOf(req.body);if(body&&['GET','HEAD'].indexOf(req.method)>=0)throw fail('GET/HEAD cannot have a body');
            if(multipart&&!req.headers.has('content-type'))req.headers.set('content-type','multipart/form-data; boundary='+multipart.boundary);
            else if(req.body instanceof URLSearchParams&&!req.headers.has('content-type'))req.headers.set('content-type','application/x-www-form-urlencoded;charset=UTF-8');
            else if(typeof req.body==='string'&&!req.headers.has('content-type'))req.headers.set('content-type','text/plain;charset=UTF-8');
            var opts={};Object.keys(req.legado).forEach(function(k){opts[k]=req.legado[k];});opts.followRedirects=req.redirect==='follow';opts.responseType='bytes';
            var task=host.request(req.method,req.url,req.headers._data,body,opts),native=null,stream=null;
            function cleanup(){if(signal)signal.removeEventListener('abort',onAbort);}
            function onAbort(){if(native){native.close();if(stream)stream._controller.error(signal.reason);}else task.cancel();}
            if(signal)signal.addEventListener('abort',onAbort,{once:true});
            return task.then(function(result){
                native=result;if(signal&&signal.aborted){native.close();cleanup();throw signal.reason;}
                if(req.redirect==='error'&&[301,302,303,307,308].indexOf(result.status)>=0){native.close();cleanup();throw fail('Redirect rejected');}
                var response=Object.create(Response.prototype);response.status=result.status;response.statusText=result.statusText;response.url=result.url;response.redirected=result.redirected;response.type='basic';response.bodyUsed=false;response._buffer=null;response.headers=new Headers();
                Object.keys(result.headers).forEach(function(k){result.headers[k].forEach(function(v){response.headers.append(k,v);});});
                if(req.method==='HEAD'||[204,205,304].indexOf(result.status)>=0){native.close();cleanup();response.body=null;return response;}
                stream=new ReadableStream({pull:function(c){return native.read().then(function(bytes){if(bytes===null){cleanup();c.close();}else c.enqueue(bytes);},function(e){cleanup();native.close();c.error(signal&&signal.aborted?signal.reason:e);});},cancel:function(){cleanup();native.close();}});
                stream._onUse=function(){response.bodyUsed=true;};response.body=stream;return response;
            },function(e){cleanup();throw signal&&signal.aborted?signal.reason:e;});
        } catch(e){return Promise.reject(e);}
    };
    g.sleep=function(ms,options){var signal=options&&options.signal;return new Promise(function(resolve,reject){if(signal&&signal.aborted){reject(signal.reason);return;}var id=setTimeout(function(){cleanup();resolve();},ms);function cleanup(){if(signal)signal.removeEventListener('abort',cancel);}function cancel(){clearTimeout(id);cleanup();reject(signal.reason);}if(signal)signal.addEventListener('abort',cancel,{once:true});});};
    g.mapConcurrent=function(values,limit,fn){values=Array.from(values);if(!Number.isInteger(limit)||limit<1||limit>8||values.length>1024||typeof fn!=='function')return Promise.reject(fail('mapConcurrent requires <=1024 values, concurrency 1..8 and a callback'));
        var next=0,out=new Array(values.length),failed=false;
        function worker(){if(failed||next>=values.length)return Promise.resolve();var i=next++;return Promise.resolve().then(function(){return fn(values[i],i);}).then(function(v){out[i]=v;return worker();},function(e){failed=true;throw e;});}
        var jobs=[];for(var i=0;i<Math.min(limit,values.length);i++)jobs.push(worker());return Promise.all(jobs).then(function(){return out;});
    };
    // A factory receives the signal so a timeout actually cancels its underlying network work.
    g.withTimeout=function(factory,ms,options){
        if(typeof factory!=='function')return Promise.reject(fail('withTimeout expects a function receiving AbortSignal'));
        if(typeof ms!=='number'||!Number.isFinite(ms)||ms<0||ms>30000)return Promise.reject(fail('Timeout must be between 0 and 30000 ms','RangeError'));
        var controller=new AbortController(),outer=options&&options.signal,timer,listener;
        if(outer&&!(outer instanceof AbortSignal))return Promise.reject(fail('Expected AbortSignal'));
        if(outer&&outer.aborted)return Promise.reject(outer.reason);
        var stopped=new Promise(function(_,reject){listener=function(){controller.abort(outer.reason);reject(outer.reason);};if(outer)outer.addEventListener('abort',listener,{once:true});
            timer=setTimeout(function(){var reason=fail('Operation timed out','TimeoutError');controller.abort(reason);reject(reason);},ms);});
        var task=Promise.resolve().then(function(){controller.signal.throwIfAborted();return factory(controller.signal);});
        function clean(){clearTimeout(timer);if(outer)outer.removeEventListener('abort',listener);}
        return Promise.race([task,stopped]).then(function(value){clean();return value;},function(e){clean();throw e;});
    };
    // SSE is an async iterator over an existing response. It never reconnects or outlives the rule.
    g.readSSE=function(response){
        if(!response||!response.body)throw fail('readSSE requires a response body');
        var reader=response.body.getReader(),decoder=new TextDecoder(),buffer='',events=[],data=[],event='message',id='',retry,ended=false,atStart=true,pending=false,discardLF=false;
        function line(text){
            if(text===''){if(data.length){var item={event:event,data:data.join('\n'),id:id};if(retry!==undefined)item.retry=retry;events.push(item);}data=[];event='message';return;}
            if(text[0]===':')return;var n=text.indexOf(':'),key=n<0?text:text.slice(0,n),value=n<0?'':text.slice(n+1);if(value[0]===' ')value=value.slice(1);
            if(key==='data')data.push(value);else if(key==='event')event=value||'message';else if(key==='id'&&value.indexOf('\0')<0)id=value;else if(key==='retry'&&/^\d+$/.test(value))retry=Number(value);
        }
        function consume(text){
            if(atStart&&text.length){atStart=false;if(text.charCodeAt(0)===0xFEFF)text=text.slice(1);}
            for(var i=0;i<text.length;i++){var c=text[i];if(discardLF){discardLF=false;if(c==='\n')continue;}if(c==='\r'||c==='\n'){line(buffer);buffer='';if(c==='\r')discardLF=true;}else buffer+=c;}
            if(buffer.length+data.join('').length>1024*1024)throw fail('SSE event exceeds 1 Mi characters','RangeError');
        }
        function pull(){
            if(events.length)return Promise.resolve({done:false,value:events.shift()});if(ended)return Promise.resolve({done:true,value:undefined});
            return reader.read().then(function(r){if(r.done){ended=true;consume(decoder.decode());buffer='';data=[];reader.releaseLock();}else consume(decoder.decode(r.value,{stream:true}));return pull();});
        }
        var it={next:function(){if(pending)return Promise.reject(fail('Concurrent SSE next() is unsupported'));pending=true;return pull().then(function(r){pending=false;return r;},function(e){pending=false;if(!ended){ended=true;reader.cancel();try{reader.releaseLock();}catch(_){}}throw e;});},return:function(){if(ended)return Promise.resolve({done:true});ended=true;return reader.cancel().then(function(){reader.releaseLock();return {done:true};});}};
        it[Symbol.asyncIterator]=function(){return this;};return it;
    };
})(this, __legadoWeb);
