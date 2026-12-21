/*
 * The app's side of the print template (PreviewPage.printHtml): renders the page with the renderer of MkDocsEditor-Web
 * and gets it ready for the print with its prepareForPrint (docs/pdf.md of the backend), or a folder with
 * renderForPrint and prepareFolderForPrint (section 7). The app answers the images and the stills of 3D models by
 * their paths, so both hooks hand the path back as it is.
 */
(function () {
  'use strict'

  var bridge = window.MkDocsPrintBridge

  function samePath(src) {
    return Promise.resolve(src)
  }

  function describe(error) {
    return String((error && error.stack) || error)
  }

  window.MkDocsPrint = {
    /**
     * @param source the markdown of the page
     * @param options header ({title, path, changed, url}), wikiUrl and pagePath of prepareForPrint
     */
    start: function (source, options) {
      var root = document.getElementById('content')
      try {
        root.innerHTML = MkDocsRenderer.renderPage(source).html
      } catch (e) {
        bridge.failed(describe(e))
        return
      }
      MkDocsRenderer.prepareForPrint(root, {
        resolveImage: samePath,
        modelStill: samePath,
        header: options.header,
        wikiUrl: options.wikiUrl || undefined,
        pagePath: options.pagePath,
      }).then(ready, fail)
    },

    /**
     * Renders a page of a folder print into an element of its own, with its images held back until printFolder.
     *
     * @return how many pictures it has, -1 if it could not be rendered (the bridge hears why)
     */
    addPage: function (source) {
      var root = document.createElement('article')
      root.className = 'markdown-preview'
      try {
        root.innerHTML = MkDocsRenderer.renderForPrint(source)
      } catch (e) {
        bridge.failed(describe(e))
        return -1
      }
      folderPages.push(root)
      document.body.insertBefore(root, document.body.querySelector('script'))
      return root.querySelectorAll('img').length
    },

    /**
     * Prints the pages of addPage that the options list, in their order, behind a contents page.
     *
     * @param options folder ({title, path, url}), pages ([{index, header}], index the place in the order of addPage)
     * and wikiUrl
     */
    printFolder: function (options) {
      var printed = options.pages.map(function (page) {
        return { root: folderPages[page.index], header: page.header }
      })
      var kept = printed.map(function (page) {
        return page.root
      })
      folderPages.forEach(function (root) {
        if (kept.indexOf(root) < 0) root.remove()
      })
      var single = document.getElementById('content')
      if (single) single.remove()
      stop = new AbortController()
      MkDocsRenderer.prepareFolderForPrint({
        resolveImage: samePath,
        modelStill: samePath,
        folder: options.folder,
        pages: printed,
        wikiUrl: options.wikiUrl || undefined,
        onProgress: function (done, total) {
          bridge.progress(done, total)
        },
        // cancel: no more pictures are asked for
        signal: stop.signal,
      }).then(ready, fail)
    },

    /** stops a folder print that is loading its pictures */
    cancel: function () {
      if (stop) stop.abort()
    },
  }

  /** the pages of a folder print, in the order addPage got them */
  var folderPages = []
  var stop = null

  function ready(result) {
    bridge.ready(JSON.stringify(result.missingImages || []))
  }

  function fail(e) {
    bridge.failed(describe(e))
  }

  // the last script of the page: from here on the app can start
  if (bridge) bridge.pageReady()
})()
