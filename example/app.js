// ii-dictate example: a text area and a button. Tap the button and speak; tap again (or pause) to stop
const dictate = require("uk.co.rubiqa.dictate");

const win = Ti.UI.createWindow({backgroundColor: "#fff", layout: "vertical"});
const notes = Ti.UI.createTextArea({top: 60, left: 20, right: 20, height: 200, borderColor: "#ccc", borderWidth: 1});
const button = Ti.UI.createButton({top: 20, title: "Dictate"});

win.add(notes);
win.add(button);

let strBefore = "";

dictate.addEventListener("start", () => { button.title = "Listening… tap to stop"; });
dictate.addEventListener("partial", (e) => { notes.value = strBefore + e.text; });
dictate.addEventListener("result", (e) => { notes.value = strBefore + e.text; });
dictate.addEventListener("error", (e) => { alert(e.message); });
dictate.addEventListener("end", () => { button.title = "Dictate"; });

button.addEventListener("click", () => {

    if (dictate.isListening) {
        dictate.stop();
        return;
    }

    if (! dictate.isAvailable()) {
        alert("Speech recognition isn't available on this device");
        return;
    }

    dictate.requestPermission((e) => {
        if (e.granted || e.success) {
            strBefore = notes.value ? notes.value + "\n" : "";
            dictate.start({locale: "en-GB"});
        }
    });

});

win.open();
