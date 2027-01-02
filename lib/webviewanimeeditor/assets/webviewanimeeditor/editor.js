'use strict';

// ---------- Utilidades comunes ----------

function porId(id) {
  return document.getElementById(id);
}

function crear(etiqueta, texto, clase) {
  var nodo = document.createElement(etiqueta);
  nodo.textContent = texto || '';
  if (clase) nodo.className = clase;
  return nodo;
}

function botonCon(texto, alTocar) {
  var boton = crear('button', texto);
  boton.onclick = alTocar;
  return boton;
}

function botonCancelar(caja) {
  return botonCon('Cancelar', function () { caja.textContent = ''; });
}

// Un cuadro auxiliar solo se ve si el copiado falla
function copiarTexto(campo, aviso) {
  campo.hidden = false;
  campo.select();
  var copiado = document.execCommand('copy');
  if (campo.classList.contains('auxiliar')) campo.hidden = copiado;
  aviso.textContent = copiado ? 'Copiado' : 'Copia el texto del cuadro';
}

// Devuelve el texto de la respuesta; si hubo un error, lo lanza como mensaje
function enviar(ruta, datos) {
  return fetch(ruta, { method: 'POST', body: new URLSearchParams(datos) }).then(
    function (r) {
      return r.text().then(function (t) {
        if (!r.ok) throw new Error(t);
        return t;
      });
    },
    function () { throw new Error('Sin respuesta: vuelve a abrir la página'); }
  );
}

// Envía y muestra en [aviso] tanto el resultado como el error
function enviarYAvisar(ruta, datos, aviso) {
  return enviar(ruta, datos)
    .then(function (t) { aviso.textContent = t; })
    .catch(function (e) { aviso.textContent = e.message; });
}

// El primer toque pide confirmar y el segundo ejecuta. Devuelve cómo reiniciar el botón
function dobleToque(boton, textoSeguro, accion, permitido) {
  var original = boton.textContent;
  var seguro = false;
  function reiniciar() {
    seguro = false;
    boton.textContent = original;
  }
  boton.onclick = function () {
    if (permitido && !permitido()) return;
    if (!seguro) {
      seguro = true;
      boton.textContent = textoSeguro;
      return;
    }
    accion(reiniciar);
  };
  return reiniciar;
}

// ---------- MyAnimeList ----------

function agregarFicha(caja, valor, texto, portada, grupo) {
  var fila = crear('label', '', 'ficha');
  var radio = document.createElement('input');
  radio.type = 'radio';
  radio.name = grupo;
  radio.value = valor;
  fila.appendChild(radio);
  if (portada) {
    var imagen = document.createElement('img');
    imagen.src = portada;
    fila.appendChild(imagen);
  }
  fila.appendChild(document.createTextNode(texto));
  caja.appendChild(fila);
}

// AniList no pide clave y entrega el ID de MyAnimeList (idMal)
function buscarFicha(nombre, caja, grupo) {
  caja.textContent = 'Buscando...';
  var consulta = 'query ($q: String) { Page(perPage: 8) { media(search: $q, type: ANIME) ' +
    '{ idMal title { romaji } format episodes seasonYear coverImage { medium } } } }';
  fetch('https://graphql.anilist.co', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'Accept': 'application/json' },
    body: JSON.stringify({ query: consulta, variables: { q: nombre.trim() } })
  }).then(function (r) {
    if (!r.ok) throw new Error('HTTP ' + r.status);
    return r.json();
  }).then(function (json) {
    var lista = json.data.Page.media.filter(function (m) { return m.idMal; });
    caja.textContent = lista.length ? '' : 'Sin coincidencias';
    lista.forEach(function (m) {
      var datos = [m.seasonYear, m.format, m.episodes ? m.episodes + ' eps' : null].filter(Boolean).join(' · ');
      agregarFicha(caja, m.idMal, m.title.romaji + ' (' + datos + ')', m.coverImage.medium, grupo);
    });
    if (lista.length) agregarFicha(caja, '', 'Sin cambios', null, grupo);
  }).catch(function (e) {
    caja.textContent = 'No se pudo buscar: ' + e.message;
  });
}

// Completa un menú <details> con el buscador. [nombre] devuelve el texto a buscar
function panelMal(menu, textoBoton, nombre, grupo) {
  var resultados = document.createElement('div');
  var manual = crear('input', '', 'texto');
  manual.placeholder = 'O pega el ID o enlace de MyAnimeList';
  var buscar = botonCon(textoBoton, function () { buscarFicha(nombre(), resultados, grupo); });
  menu.querySelector('summary').after(buscar, resultados, manual);
  return {
    manual: manual,
    // Lo escrito a mano manda sobre la ficha marcada; null si no es válido
    elegida: function () {
      var texto = manual.value.trim();
      if (texto) {
        var id = texto.match(/anime\/(\d+)/) || texto.match(/^(\d+)$/);
        return id ? id[1] : null;
      }
      var marcada = resultados.querySelector('input:checked');
      return marcada ? marcada.value : '';
    }
  };
}

function nuevoPanelMal(textoBoton, nombre, grupo) {
  var menu = crear('details', '', 'mal');
  menu.appendChild(crear('summary', '🔍 MyAnimeList'));
  var panel = panelMal(menu, textoBoton, nombre, grupo);
  panel.menu = menu;
  return panel;
}

// ---------- Listas con casillas ----------

function elegidos() {
  return Array.from(document.querySelectorAll('.sel:checked'));
}

// Envía las posiciones marcadas y recarga la lista
function aplicarMarcados(ruta, marcados, caja, extra) {
  var datos = Object.assign({ indices: marcados.map(function (c) { return c.value; }).join(',') }, extra);
  return enviar(ruta, datos)
    .then(function () { location.reload(); })
    .catch(function (e) { caja.textContent = e.message; });
}

function confirmar(caja, lineas, ruta, marcados, opcion) {
  caja.textContent = '';
  caja.appendChild(crear('h3', '¿Continuar?'));
  lineas.forEach(function (l) { caja.appendChild(crear('p', l)); });
  var casilla = document.createElement('input');
  casilla.type = 'checkbox';
  if (opcion) {
    var etiqueta = crear('label', ' ' + opcion);
    etiqueta.insertBefore(casilla, etiqueta.firstChild);
    caja.appendChild(etiqueta);
  }
  var aceptar = botonCon('Continuar de todos modos', function () {
    aceptar.disabled = true;
    aplicarMarcados(ruta, marcados, caja, { conservar: casilla.checked ? '1' : '' });
  });
  caja.appendChild(botonCancelar(caja));
  caja.appendChild(aceptar);
  caja.scrollIntoView();
}

// ---------- Añadir ----------

function paginaAdd() {
  var lista = porId('lista');
  var salida = porId('salida');
  var estado = porId('estado');
  var quitados = new Set();
  var mal = panelMal(document.querySelector('.mal'), 'Buscar con el nombre de arriba',
    function () { return porId('nombre').value; }, 'mal');

  function marcados() {
    return Array.from(lista.querySelectorAll('input:checked')).map(function (c) { return c.value; });
  }

  function campo() {
    var entrada = crear('input', '', 'texto campo');
    entrada.oninput = revisar;
    porId('campos').appendChild(entrada);
    return entrada;
  }

  // Se pueden pegar varios en un mismo campo, separados por comas o espacios
  function revisar() {
    var enlaces = [];
    document.querySelectorAll('.campo').forEach(function (c) {
      c.value.split(/[,\s]+/).forEach(function (e) {
        if (e && enlaces.indexOf(e) < 0) enlaces.push(e);
      });
    });
    lista.textContent = '';
    enlaces.forEach(function (enlace) {
      var fila = document.createElement('label');
      var casilla = document.createElement('input');
      casilla.type = 'checkbox';
      casilla.value = enlace;
      casilla.checked = !quitados.has(enlace);
      casilla.onchange = function () {
        if (casilla.checked) quitados.delete(enlace);
        else quitados.add(enlace);
        salida.value = marcados().join(',');
      };
      fila.appendChild(casilla);
      fila.appendChild(document.createTextNode(' ' + enlace));
      lista.appendChild(fila);
    });
    salida.value = marcados().join(',');
  }

  porId('otro').onclick = function () { campo().focus(); };
  porId('copiar').onclick = function () { copiarTexto(salida, estado); };
  var guardar = porId('guardar');
  guardar.onclick = function () {
    var ficha = mal.elegida();
    if (ficha === null) {
      estado.textContent = 'El ID o enlace de MyAnimeList no es válido';
      return;
    }
    guardar.disabled = true;
    estado.textContent = 'Guardando...';
    var datos = { enlaces: marcados().join(','), nombre: porId('nombre').value, mal: ficha };
    enviarYAvisar('add', datos, estado).then(function () { guardar.disabled = false; });
  };
  campo();
}

// ---------- Enlaces guardados ----------

function paginaSaved() {
  function titulo(menu) {
    return menu.querySelector('summary').firstChild.textContent.trim();
  }

  function limpio(texto) {
    return texto.normalize('NFD').replace(/[\u0300-\u036f]/g, '').toLowerCase();
  }

  // Muestra las coincidencias y abre los menús que las contienen
  function filtrar(caja, texto, heredado) {
    var hay = false;
    caja.querySelectorAll(':scope > .fila, :scope > .familia').forEach(function (nodo) {
      var menu = nodo.classList.contains('fila') ? nodo.querySelector(':scope > .guardado') : nodo;
      var propio = heredado || limpio(titulo(menu)).includes(texto);
      var dentro = filtrar(menu, texto, texto !== '' && propio);
      nodo.style.display = propio || dentro ? '' : 'none';
      if (texto && dentro && !propio && !menu.open) {
        menu.open = true;
        menu.dataset.abierto = '1';
      }
      if (!texto && menu.dataset.abierto) {
        menu.open = false;
        delete menu.dataset.abierto;
      }
      hay = hay || propio || dentro;
    });
    return hay;
  }

  var busqueda = porId('busqueda');
  busqueda.oninput = function () {
    filtrar(porId('lista'), limpio(busqueda.value.trim()), false);
  };
  porId('lupa').onclick = function () {
    busqueda.hidden = !busqueda.hidden;
    if (busqueda.hidden) {
      busqueda.value = '';
      busqueda.oninput();
    } else {
      busqueda.focus();
    }
  };

  // Antes de borrar se muestra qué se va y qué se queda
  porId('borrar').onclick = function () {
    var marcados = elegidos();
    var caja = porId('confirma');
    if (!marcados.length) {
      caja.textContent = 'Marca al menos uno';
      return;
    }
    var lineas = marcados.map(function (c) {
      var menu = c.parentNode.querySelector('.guardado');
      return '• ' + titulo(menu) + ' · ' + menu.querySelector('summary small').textContent;
    });
    lineas.push('No se borra nada: puedes restaurarlo desde la papelera.');
    confirmar(caja, lineas, 'saved/delete', marcados);
  };

  function leer(ruta) {
    return fetch(ruta).then(function (r) {
      var revisar = r.headers.get('X-Revisar');
      return r.text().then(function (t) {
        if (!r.ok) throw new Error(t);
        return { texto: t, revisar: revisar };
      });
    });
  }

  // Muestra lo guardado y, si toca, comprueba de fondo si cambió
  function cargar(caja, ruta) {
    return leer(ruta).then(function (actual) {
      caja.innerHTML = actual.texto;
      if (!actual.revisar) return;
      leer(ruta + '/nuevo').then(function (nuevo) {
        if (nuevo.texto === actual.texto) return;
        var boton = botonCon('Hay cambios: actualizar', function () { caja.innerHTML = nuevo.texto; });
        caja.insertBefore(boton, caja.firstChild);
      }).catch(function () {});
    }).catch(function (e) {
      caja.textContent = e.message;
    });
  }

  document.addEventListener('toggle', function (e) {
    var menu = e.target;
    if (!menu.classList.contains('guardado') || !menu.open || menu.dataset.cargado) return;
    menu.dataset.cargado = '1';
    var base = 'saved/' + menu.dataset.i + '/';
    // Primero los episodios; los enlaces después, para que no compitan
    cargar(menu.querySelector('[data-parte=eps]'), base + 'eps').then(function () {
      cargar(menu.querySelector('[data-parte=links]'), base + 'links');
    });
  }, true);
}

// ---------- Papelera ----------

function paginaHidden() {
  var caja = porId('confirma');

  // El anime nuevo se puede nombrar y asignar a su ficha antes de crearlo
  function formularioNuevo(marcados, sugerido) {
    caja.textContent = '';
    caja.appendChild(crear('h3', 'Anime nuevo'));
    var nombre = crear('input', '', 'texto');
    nombre.value = sugerido;
    var mal = nuevoPanelMal('Buscar con este nombre', function () { return nombre.value; }, 'nuevo');
    var aceptar = botonCon('Crear', function () {
      var ficha = mal.elegida();
      if (ficha === null) {
        mal.manual.value = '';
        mal.manual.placeholder = 'Ese ID o enlace no es válido';
        return;
      }
      aplicarMarcados('hidden/restore', marcados, caja, { destino: 'nuevo', nombre: nombre.value, mal: ficha });
    });
    [nombre, mal.menu, aceptar, botonCancelar(caja)].forEach(function (n) { caja.appendChild(n); });
    caja.scrollIntoView();
  }

  porId('restaurar').onclick = function () {
    var marcados = elegidos();
    if (!marcados.length) {
      caja.textContent = 'Marca al menos uno';
      return;
    }
    var grupos = new Set(marcados.map(function (c) { return c.dataset.grupo; }));
    if (grupos.size > 1) {
      caja.textContent = 'Restaura por separado los episodios de cada división y el resto';
      return;
    }
    if (!marcados[0].dataset.grupo) {
      aplicarMarcados('hidden/restore', marcados, caja);
      return;
    }
    caja.textContent = '';
    caja.appendChild(crear('h3', 'Restaurar en:'));
    Array.from(marcados[0].parentNode.nextElementSibling.nextElementSibling.children).forEach(function (d) {
      caja.appendChild(botonCon(d.textContent, function () {
        if (d.dataset.valor === 'nuevo') formularioNuevo(marcados, d.textContent.replace('Nuevo: ', ''));
        else aplicarMarcados('hidden/restore', marcados, caja, { destino: d.dataset.valor });
      }));
    });
    caja.appendChild(botonCancelar(caja));
    caja.scrollIntoView();
  };

  porId('eliminar').onclick = function () {
    var marcados = elegidos();
    var avisos = marcados.map(function (c) { return c.parentNode.nextElementSibling; });
    if (!marcados.length || avisos.some(function (d) { return !d.children.length; })) {
      caja.textContent = 'Solo los enlaces se pueden borrar: un anime de dentro o un episodio se restaura';
      return;
    }
    var lineas = [];
    avisos.forEach(function (d) {
      Array.from(d.children).forEach(function (p) { lineas.push(p.textContent); });
    });
    confirmar(caja, lineas, 'hidden/delete', marcados, 'Conservar lo que armé');
  };
}

// ---------- Exportar e importar ----------

function paginaBackup() {
  var estado = porId('estado');
  var entrada = porId('entrada');
  porId('copiar').onclick = function () { copiarTexto(porId('salida'), estado); };
  var reiniciar = dobleToque(porId('restaurar'), 'Toca otra vez para reemplazar todo', function (listo) {
    enviarYAvisar('backup', { copia: entrada.value }, estado);
    listo();
  }, function () {
    if (entrada.value.trim()) return true;
    estado.textContent = 'Pega primero la copia';
    return false;
  });
  entrada.oninput = reiniciar;
}

// ---------- Editar un anime ----------

function episodios() {
  return Array.from(document.querySelectorAll('.ep'));
}

// Al separar o dividir se ven todos los episodios y se oculta lo que no aplica
function ocultarResto(oculto, otroModo) {
  document.querySelectorAll('.enlace, #aplicar, #copiar, #salida, #papelera, #avisoPapelera, #ocultar, #avisoOcultar, ' + otroModo)
    .forEach(function (n) { n.style.display = oculto ? 'none' : ''; });
}

// Devuelve cómo dejar la página como estaba
function entrarEnModo(otroModo) {
  var previas = episodios().map(function (c) { return c.checked; });
  var ocultos = Array.from(document.querySelectorAll('.fila label[hidden]'));
  ocultos.forEach(function (n) { n.hidden = false; });
  document.querySelectorAll('.fila details').forEach(function (d) { d.open = true; });
  ocultarResto(true, otroModo);
  return function () {
    episodios().forEach(function (c, i) { c.checked = previas[i]; });
    ocultos.forEach(function (n) { n.hidden = true; });
    ocultarResto(false, otroModo);
  };
}

function nombresDe(casillas) {
  return casillas.map(function (c) { return c.parentNode.textContent.trim(); }).join(', ');
}

function valoresDe(casillas) {
  return casillas.map(function (c) { return c.value; }).join(',');
}

function paginaEditar() {
  var estado = porId('estado');
  if (!estado) return;
  var nombre = porId('nombre');
  var usar = porId('usarEstado');
  var manual = porId('estadoManual');
  var mal = panelMal(document.querySelector('.mal'), 'Buscar con el nombre de arriba',
    function () { return nombre.value; }, 'mal');

  usar.onchange = function () { manual.hidden = usar.checked; };

  porId('aplicar').onclick = function () {
    var ocultos = episodios().filter(function (c) { return !c.checked; });
    if (ocultos.length && ocultos.length === episodios().length) {
      estado.textContent = 'Deja al menos un episodio marcado';
      return;
    }
    var datos = { ocultos: valoresDe(ocultos) };
    if (nombre.value !== nombre.defaultValue) datos.nombre = nombre.value;
    var ficha = mal.elegida();
    if (ficha === null) {
      estado.textContent = 'El ID o enlace de MyAnimeList no es válido';
      return;
    }
    if (ficha) datos.mal = ficha;
    datos.estado = usar.checked ? '' : manual.value;
    enviarYAvisar(location.href, datos, estado);
  };

  porId('copiar').onclick = function () {
    var salida = porId('salida');
    salida.value = valoresDe(Array.from(document.querySelectorAll('.enlace:checked')));
    copiarTexto(salida, estado);
  };

  // La casilla del enlace marca sus episodios, y al revés
  document.addEventListener('change', function (e) {
    var fila = e.target.closest('.fila');
    if (!fila) return;
    var enlace = fila.querySelector('.enlace');
    var propios = Array.from(fila.querySelectorAll('.ep'));
    if (e.target === enlace) {
      propios.forEach(function (c) { c.checked = enlace.checked; });
    } else {
      enlace.checked = propios.some(function (c) { return c.checked; });
    }
  });

  if (porId('modoSeparar')) modoSeparar();
  if (porId('modoDividir')) modoDividir();
  if (porId('quitar')) quitarDivision();
  if (porId('papelera')) enviarAPapelera();
  if (porId('ocultar')) ocultarAnime();
}

function modoSeparar() {
  var boton = porId('modoSeparar');
  var panel = porId('panelSeparar');
  var caja = porId('confirmaSeparar');
  var aviso = porId('avisoSeparar');
  var restaurarPagina;

  function salir() {
    restaurarPagina();
    caja.textContent = '';
    panel.hidden = true;
    boton.hidden = false;
  }

  boton.onclick = function () {
    restaurarPagina = entrarEnModo('#modoDividir');
    episodios().forEach(function (c) { c.checked = false; });
    aviso.textContent = '';
    panel.hidden = false;
    boton.hidden = true;
  };
  porId('cancelarSeparar').onclick = salir;

  porId('confirmarSeparar').onclick = function () {
    var marcados = episodios().filter(function (c) { return c.checked; });
    caja.textContent = '';
    if (!marcados.length || marcados.length === episodios().length) {
      caja.textContent = 'Marca al menos uno y deja al menos otro sin marcar';
      return;
    }
    var lista = crear('p', 'Se separarán: ' + nombresDe(marcados));
    var seguir = botonCon('Continuar', function () {
      seguir.disabled = true;
      enviar(location.href, { separar: valoresDe(marcados) })
        .then(function (t) {
          salir();
          marcados.forEach(function (c) { c.parentNode.remove(); });
          boton.hidden = true;
          aviso.textContent = t;
        })
        .catch(function (e) {
          seguir.disabled = false;
          lista.textContent = e.message;
        });
    });
    caja.appendChild(lista);
    caja.appendChild(seguir);
  };
}

function enviarAPapelera() {
  var boton = porId('papelera');
  dobleToque(boton, 'Toca otra vez para confirmar', function () {
    boton.disabled = true;
    enviarYAvisar(location.href, { papelera: '1' }, porId('avisoPapelera'));
  });
}

function ocultarAnime() {
  var boton = porId('ocultar');
  dobleToque(boton, 'Toca otra vez para confirmar', function () {
    boton.disabled = true;
    enviarYAvisar(location.href, { ocultar: '1' }, porId('avisoOcultar'));
  });
}

function quitarDivision() {
  var boton = porId('quitar');
  dobleToque(boton, 'Toca otra vez para confirmar', function () {
    boton.disabled = true;
    enviarYAvisar(location.href, { quitar: '1' }, porId('avisoQuitar'));
  });
}

// Cada parte tiene su color y su número; las casillas toman el de la parte elegida
function modoDividir() {
  var colores = ['#4da3ff', '#ff9f43', '#2ecc71', '#e056fd', '#ff5e57', '#f9ca24'];
  var actual = 0;
  var ancla = -1;
  var activo = false;
  var fichas = [];
  var restaurarPagina;
  var boton = porId('modoDividir');
  var panel = porId('panelDividir');
  var cuantas = porId('cuantas');
  var partes = porId('partes');
  var caja = porId('confirmaDividir');
  var barra = porId('barraPartes');

  function deParte(i) {
    return episodios().filter(function (c) { return c.dataset.parte === String(i); });
  }

  function pintar(casilla, parte) {
    if (parte === null) delete casilla.dataset.parte;
    else casilla.dataset.parte = parte;
    casilla.checked = parte !== null;
    casilla.style.accentColor = parte === null ? '' : colores[parte];
    casilla.parentNode.style.borderLeft = parte === null ? '' : '6px solid ' + colores[parte];
    var marca = casilla.parentNode.querySelector('.marca') ||
      casilla.parentNode.appendChild(crear('small', '', 'marca'));
    marca.textContent = parte === null ? '' : ' · Parte ' + (parte + 1);
  }

  function contar() {
    barra.querySelectorAll('button').forEach(function (b, i) {
      b.textContent = (i === actual ? '▶ ' : '') + 'Parte ' + (i + 1) + ' (' + deParte(i).length + ')';
    });
  }

  function seccion(i, titulo) {
    var bloque = document.createElement('div');
    bloque.style.margin = '16px 0';
    var encabezado = crear('p', 'Parte ' + (i + 1));
    encabezado.style.borderLeft = '6px solid ' + colores[i];
    encabezado.style.paddingLeft = '8px';
    var nombre = crear('input', '', 'texto nombreParte');
    nombre.value = i ? titulo + ' ' + (i + 1) : titulo;
    var mal = nuevoPanelMal('Buscar con el nombre de esta parte', function () { return nombre.value; }, 'mal' + i);
    fichas.push(mal);
    [encabezado, nombre, mal.menu].forEach(function (n) { bloque.appendChild(n); });
    return bloque;
  }

  // Queda fija arriba para cambiar de parte sin volver a subir
  function botonParte(i) {
    var elegir = botonCon('', function () {
      actual = i;
      ancla = -1;
      contar();
    });
    elegir.style.background = colores[i];
    elegir.style.color = '#111';
    return elegir;
  }

  function armar() {
    actual = 0;
    ancla = -1;
    fichas = [];
    partes.textContent = '';
    caja.textContent = '';
    barra.textContent = '';
    barra.hidden = false;
    episodios().forEach(function (c) { pintar(c, null); });
    var titulo = porId('nombre').defaultValue;
    for (var i = 0; i < Number(cuantas.value); i++) {
      partes.appendChild(seccion(i, titulo));
      barra.appendChild(botonParte(i));
    }
    contar();
  }

  function salir() {
    activo = false;
    barra.hidden = true;
    episodios().forEach(function (c) { pintar(c, null); });
    restaurarPagina();
    panel.hidden = true;
    boton.hidden = false;
  }

  document.addEventListener('click', function (e) {
    if (!activo || !e.target.classList.contains('ep')) return;
    var todos = episodios();
    var indice = todos.indexOf(e.target);
    var seguidos = porId('seguidos').checked;
    if (seguidos && ancla >= 0) {
      todos.slice(Math.min(ancla, indice), Math.max(ancla, indice) + 1)
        .forEach(function (c) { pintar(c, actual); });
      ancla = -1;
    } else {
      var quitar = !seguidos && e.target.dataset.parte === String(actual);
      pintar(e.target, quitar ? null : actual);
      ancla = seguidos ? indice : -1;
    }
    // El navegador ya cambió la casilla: se deja como corresponde a su parte
    var elegida = e.target;
    setTimeout(function () { elegida.checked = elegida.dataset.parte !== undefined; contar(); }, 0);
  });

  boton.onclick = function () {
    restaurarPagina = entrarEnModo('#modoSeparar');
    activo = true;
    panel.hidden = false;
    boton.hidden = true;
    armar();
  };
  cuantas.onchange = armar;
  porId('cancelarDividir').onclick = salir;

  porId('confirmarDividir').onclick = function () {
    caja.textContent = '';
    var datos = { partes: cuantas.value };
    var resumen = [];
    var nombres = partes.querySelectorAll('.nombreParte');
    for (var i = 0; i < nombres.length; i++) {
      var propios = deParte(i);
      var ficha = fichas[i].elegida();
      if (!propios.length || ficha === null) {
        caja.textContent = !propios.length
          ? 'La parte ' + (i + 1) + ' no tiene episodios'
          : 'Revisa la ficha de la parte ' + (i + 1);
        return;
      }
      datos['nombre' + i] = nombres[i].value;
      datos['claves' + i] = valoresDe(propios);
      datos['mal' + i] = ficha;
      resumen.push(nombres[i].value + ': ' + propios.length + ' episodios');
    }
    resumen.forEach(function (linea) { caja.appendChild(crear('p', linea)); });
    var faltan = episodios().filter(function (c) { return c.dataset.parte === undefined; });
    if (faltan.length) {
      caja.appendChild(crear('p', 'Dejas ' + faltan.length + ' sin asignar: ' + nombresDe(faltan) +
        '. Se ocultarán y se enviarán a la papelera; puedes restaurarlos desde allí.'));
      caja.appendChild(botonCon('Volver a revisar', function () { caja.textContent = ''; }));
    }
    var seguir = botonCon('Continuar', function () {
      seguir.disabled = true;
      enviar(location.href, datos)
        .then(function (t) {
          salir();
          boton.hidden = true;
          ocultarResto(true, '#modoSeparar');
          porId('avisoDividir').textContent = t;
        })
        .catch(function (e) {
          seguir.disabled = false;
          caja.appendChild(crear('p', e.message));
        });
    });
    caja.appendChild(seguir);
  };
}

// ---------- Arranque ----------

var paginas = {
  add: paginaAdd,
  saved: paginaSaved,
  hidden: paginaHidden,
  backup: paginaBackup,
  editar: paginaEditar
};
var iniciar = paginas[document.body.dataset.pagina];
if (iniciar) iniciar();
